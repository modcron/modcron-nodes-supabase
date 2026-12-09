// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.modcron.kit.KitAnswer;
import com.modcron.node.Attachment;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.node.ObjectNode;

/**
 * Supabase Storage: uploads a file of the Modcron message to a bucket, or downloads a file of a
 * bucket onto the Modcron message. An upload is made once: once it may have reached Supabase it is
 * never sent again, so a lost answer is an error that says it may or may not have been carried out.
 */
@NodeType(
    id = "supabase-storage",
    name = "Supabase Storage",
    category = "supabase",
    icon = "brand-supabase",
    simulateSafe = true,
    description =
        "Uploads or downloads one file of a Supabase Storage bucket for each Modcron message. upload: an"
            + " attachment of the Modcron message is sent to the bucket under the path given, streamed"
            + " without being held whole in working memory; a file already there is refused unless 'If the"
            + " file is there' says replace it. download: the file is put on the Modcron message as an"
            + " attachment (up to 50 MB), and the result says its size and type. An upload is never repeated"
            + " once it may have reached Supabase: if the answer is lost, the error says it may or may not"
            + " have been carried out. With the anon key the bucket's policies decide what is allowed. Anything"
            + " Supabase refuses goes to the error output in words. When simulated nothing is uploaded or"
            + " downloaded: the result shows what would be done."
            + Help.NOT_TRIED)
public class SupabaseStorage implements ProcessNode<SupabaseStorage.Config> {

  static final String RESULT_PATH = "payload.supabase";

  static final String UPLOAD = "upload";
  static final String DOWNLOAD = "download";

  static final List<String> OPERATIONS = List.of(UPLOAD, DOWNLOAD);

  public record Config(
      @Field(
              label = "Project",
              kind = FieldKind.SERVICE,
              serviceType = "supabase-project",
              required = true,
              help = Help.PROJECT)
          String project,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {UPLOAD, DOWNLOAD},
              defaultValue = "\"" + UPLOAD + "\"",
              help =
                  "upload: send an attachment of the Modcron message to the bucket. download: get a file of"
                      + " the bucket and attach it to the Modcron message.")
          String operation,
      @Field(
              label = "Bucket",
              templates = true,
              required = true,
              help = "The bucket's name (Storage in the Supabase dashboard). May use {{path}}.")
          String bucket,
      @Field(
              label = "Path in the bucket",
              templates = true,
              required = true,
              help =
                  "The file's path in the bucket, such as reports/2026/may.pdf. Folders are made as needed."
                      + " Letters, digits and the characters Supabase takes in an object's name; no empty"
                      + " part, . or ... May use {{path}}.")
          String path,
      @Field(
              label = "Attachment",
              templates = true,
              showWhen = "operation=" + UPLOAD,
              help =
                  "The name of the attachment to upload. Empty: the Modcron message's only attachment (an"
                      + " error names them if there are several). May use {{path}}.")
          String attachment,
      @Field(
              label = "Content type",
              templates = true,
              showWhen = "operation=" + UPLOAD,
              help =
                  "Optional. The file's media type, such as image/png. Empty: the attachment's own, or"
                      + " application/octet-stream. May use {{path}}.")
          String contentType,
      @Field(
              label = "If the file is there",
              kind = FieldKind.SELECT,
              options = {"refuse", "replace it"},
              defaultValue = "\"refuse\"",
              showWhen = "operation=" + UPLOAD,
              help =
                  "refuse: a file already at the path is an error, and is left as it is. replace it: it is"
                      + " overwritten.")
          String ifThere,
      @Field(
              label = "Attach as",
              templates = true,
              showWhen = "operation=" + DOWNLOAD,
              help =
                  "Optional. The attachment's name on the Modcron message. Empty: the last part of the"
                      + " path. May use {{path}}.")
          String attachAs,
      @Field(
              label = "Largest download (MiB)",
              kind = FieldKind.NUMBER,
              defaultValue = "50",
              showWhen = "operation=" + DOWNLOAD,
              help =
                  "The largest file a download takes, 1 to 50 MiB; a larger one is refused in words. A file is"
                      + " held whole in the server's working memory, which is about 16 MiB on a 128 MB server:"
                      + " a file larger than the server can hold is refused in words (the draft check warns"
                      + " when this is more than this server holds at once).")
          Integer largestMib,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help =
                  "Where the result is written: {bucket, path, size, contentType, key} for an upload,"
                      + " {bucket, path, size, contentType, attachment} for a download. Must be under"
                      + " payload. When simulated, what would be done.")
          String resultPath) {}

  private volatile SupabaseApi api;
  private volatile boolean alarmRaised;

  @Override
  public void start(NodeHost<Config> host) {
    try {
      api = SupabaseApi.of(host, host.config().project(), cap(host.config()));
    } catch (NodeError e) {
      host.alarm(e.getMessage());
      host.log().error(e.getMessage());
    }
  }

  /** The largest download in bytes. */
  static long cap(Config c) {
    int mib = c.largestMib() == null ? 50 : c.largestMib();
    return Math.max(1, Math.min(50, mib)) * 1024L * 1024;
  }

  @Override
  public void stop(NodeHost<Config> host) {
    SupabaseApi a = api;
    if (a != null) {
      a.close();
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    if (!Support.blank(c.operation()) && !OPERATIONS.contains(c.operation())) {
      problems.add(Problem.error("operation", "Not one of: " + String.join(", ", OPERATIONS) + "."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    Support.checkTemplate("bucket", c.bucket(), problems);
    Support.checkTemplate("path", c.path(), problems);
    Support.checkTemplate("attachment", c.attachment(), problems);
    Support.checkTemplate("contentType", c.contentType(), problems);
    Support.checkTemplate("attachAs", c.attachAs(), problems);
    if (c.largestMib() != null && (c.largestMib() < 1 || c.largestMib() > 50)) {
      problems.add(Problem.error("largestMib", "From 1 to 50 MiB."));
    } else if (draft != null && draft.workingMemory() > 0 && !UPLOAD.equals(c.operation())) {
      long held = draft.workingMemory();
      if (cap(c) > held) {
        problems.add(
            Problem.warning(
                "largestMib",
                "A file of up to " + (cap(c) >> 20) + " MiB is more than this server can hold at once ("
                    + Support.mib(held) + " of working memory; a 128 MB server holds about 16 MiB): a larger file is refused in words."));
      }
    }
    return problems;
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    Config c = host.config();
    String op = Support.blank(c.operation()) ? UPLOAD : c.operation();
    SupabaseApi a = SupabaseApi.current(api, host, c.project(), cap(c));
    if (a != api) {
      boolean wasBroken = api == null;
      api = a;
      if (wasBroken) {
        host.clearAlarm();
      }
    }
    String bucket = Support.required(c.bucket(), in, "bucket");
    String path = Support.required(c.path(), in, "path in the bucket");
    String address = SupabaseApi.objectPath(bucket, path);
    Message out;
    try {
      out =
          switch (op) {
            case UPLOAD -> upload(in, host, a, bucket, path, address);
            case DOWNLOAD -> download(in, host, a, bucket, path, address);
            default -> throw new NodeError("Unknown operation '" + op + "'");
          };
    } catch (NodeError e) {
      if (SupabaseApi.keyRefused(e)) {
        alarmRaised = true;
        host.alarm(
            "Supabase refused the API key of the service '"
                + c.project()
                + "' ("
                + e.getMessage()
                + "): give the service a key that is still valid");
      }
      throw e;
    }
    if (alarmRaised) {
      alarmRaised = false;
      host.clearAlarm();
    }
    return Outputs.to("out", out);
  }

  private Message upload(Message in, NodeHost<Config> host, SupabaseApi a, String bucket, String path, String address)
      throws Exception {
    Config c = host.config();
    Attachment file = attachment(in, Support.text(c.attachment(), in));
    String type = Support.text(c.contentType(), in);
    if (type.isEmpty()) {
      type = Support.blank(file.contentType()) ? "application/octet-stream" : file.contentType();
    }
    boolean replace = "replace it".equals(c.ifThere());
    ObjectNode r = Support.F.objectNode();
    r.put("bucket", bucket.strip());
    r.put("path", path.strip().replaceAll("^/+", ""));
    r.put("size", file.size());
    r.put("contentType", type);
    if (a.simulating()) {
      r.put("simulated", true);
      r.put("replace", replace);
      host.log().info("Simulated: upload of " + Support.mib(file.size()) + " to " + bucket.strip() + ", nothing sent");
      return Support.write(in, c.resultPath(), r);
    }
    var answer = a.upload(address, file, type, replace);
    r.put("key", answer.path("Key").asString(bucket.strip() + "/" + path.strip().replaceAll("^/+", "")));
    if (answer.has("Id")) {
      r.put("id", answer.path("Id").asString());
    }
    return Support.write(in, c.resultPath(), r);
  }

  private static Attachment attachment(Message in, String name) throws NodeError {
    var all = in.attachments();
    if (!name.isEmpty()) {
      Attachment f = all.get(name);
      if (f == null) {
        throw new NodeError(
            "The Modcron message has no attachment named '"
                + Support.cut(name, 60)
                + "'"
                + (all.isEmpty() ? " (it has no attachments)" : " (it has: " + String.join(", ", all.keySet()) + ")"));
      }
      return f;
    }
    if (all.isEmpty()) {
      throw new NodeError("The Modcron message has no attachment to upload");
    }
    if (all.size() > 1) {
      throw new NodeError(
          "The Modcron message has " + all.size() + " attachments (" + String.join(", ", all.keySet())
              + "): name the one to upload in Attachment");
    }
    return all.values().iterator().next();
  }

  private Message download(Message in, NodeHost<Config> host, SupabaseApi a, String bucket, String path, String address)
      throws Exception {
    Config c = host.config();
    String clean = path.strip().replaceAll("^/+", "");
    String name = Support.text(c.attachAs(), in);
    if (name.isEmpty()) {
      name = clean.substring(clean.lastIndexOf('/') + 1);
    }
    ObjectNode r = Support.F.objectNode();
    r.put("bucket", bucket.strip());
    r.put("path", clean);
    r.put("attachment", name);
    if (a.simulating()) {
      r.put("simulated", true);
      host.log().info("Simulated: download of " + bucket.strip() + "/" + clean + ", nothing fetched");
      return Support.write(in, c.resultPath(), r);
    }
    try (KitAnswer answer = a.download(address)) {
      r.put("size", answer.size());
      r.put("contentType", answer.contentType());
      Message withFile = answer.attachTo(in, name);
      return Support.write(withFile, c.resultPath(), r);
    }
  }
}
