// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.supabase;

import com.modcron.kit.CallFailed;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Overloaded;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Supabase: one operation on a table of a project's database per Modcron message, through its REST
 * API (PostgREST): select, insert, update, upsert and delete rows, or call a database function. An
 * insert, update, upsert or function call is made once: once it may have reached Supabase it is never
 * sent again (a repeat could make a row twice or change it twice), so a lost answer is an error that
 * says it may or may not have been carried out. A 429 (Supabase did nothing) is waited out and tried
 * again.
 */
@NodeType(
    id = "supabase",
    name = "Supabase",
    category = "supabase",
    icon = "brand-supabase",
    simulateSafe = true,
    description =
        "Does one thing with the rows of a Supabase table for each Modcron message: select rows (with"
            + " filters, an order and a limit, following the pages up to it), insert rows, update the rows"
            + " that match filters, upsert rows (insert, or update the row that is already there), delete the"
            + " rows that match filters, or call a database function (rpc). It uses the project's REST API,"
            + " so the table must be in a schema the project exposes, and with the anon key the project's row"
            + " level security decides what is allowed. An update or a delete needs at least one filter, so"
            + " it can never change every row by mistake. An insert, update, upsert or function call is never"
            + " repeated once it may have reached Supabase: if the answer is lost, the error says it may or"
            + " may not have been carried out. Rows given are made or refused as a whole, in one request. The"
            + " result is written to the result path; anything Supabase refuses goes to the error output in"
            + " words. When simulated nothing is changed and no function is called: the result shows what"
            + " would be sent; select reads at most 10 rows."
            + Help.NOT_TRIED)
public class Supabase implements ProcessNode<Supabase.Config> {

  /** Where the result goes when no result path is set. */
  static final String RESULT_PATH = "payload.supabase";

  static final String SELECT = "select rows";
  static final String INSERT = "insert rows";
  static final String UPDATE = "update rows";
  static final String UPSERT = "upsert rows";
  static final String DELETE = "delete rows";
  static final String CALL = "call function";

  static final List<String> OPERATIONS = List.of(SELECT, INSERT, UPDATE, UPSERT, DELETE, CALL);

  /** Where the rows to insert or upsert come from when no path is set. */
  static final String ROWS_PATH = "payload.rows";

  /** Where the values to update come from when no path is set. */
  static final String ROW_PATH = "payload.row";

  /** Where a function's arguments come from when no path is set. */
  static final String ARGS_PATH = "payload.args";

  static final int DEFAULT_ROWS = 1000;
  static final int MOST_ROWS = 10_000;
  static final int PAGE = 1000;

  /** The most rows one insert or upsert takes, and the most characters of rows a node holds. */
  static final int MOST_WRITTEN = 10_000;

  static final long BODY_CHARS = 4L * 1024 * 1024;
  static final int PREVIEW_ROWS = 10;

  /** The filter operators, as the node shows them, and as PostgREST writes them. */
  static final List<String> OPERATORS =
      List.of(
          "equals",
          "does not equal",
          "is greater than",
          "is at least",
          "is less than",
          "is at most",
          "is like",
          "is like, ignoring case",
          "is null",
          "is not null",
          "is one of",
          "is not one of",
          "contains",
          "is contained in",
          "as PostgREST writes it");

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
              options = {SELECT, INSERT, UPDATE, UPSERT, DELETE, CALL},
              defaultValue = "\"" + SELECT + "\"",
              help =
                  "What to do. select rows: the rows of a table or view, up to a limit. insert rows: add one"
                      + " or more rows, from the Modcron message. update rows: change the columns given in every"
                      + " row that matches the filters. upsert rows: add rows, or change the row with the same"
                      + " key if there is one. delete rows: remove every row that matches the filters (never sent again: if the answer is lost, check the table before deleting again). call"
                      + " function: run a database function (rpc) with arguments from the Modcron message.")
          String operation,
      @Field(
              label = "Table",
              templates = true,
              required = true,
              showWhen = "operation=" + SELECT + "|" + INSERT + "|" + UPDATE + "|" + UPSERT + "|" + DELETE,
              help =
                  "The table or view's name, without its schema (that has its own field). May use {{path}}.")
          String table,
      @Field(
              label = "Function",
              templates = true,
              required = true,
              showWhen = "operation=" + CALL,
              help =
                  "The database function's name, without its schema. Supabase matches the arguments by"
                      + " name. May use {{path}}.")
          String function,
      @Field(
              label = "Schema",
              help =
                  "Optional. The schema of the table or function, when it is not the project's default"
                      + " (public). The project must expose it (Project Settings, API, Exposed schemas).")
          String schema,
      @Field(
              label = "Columns",
              templates = true,
              defaultValue = "\"*\"",
              showWhen = "operation=" + SELECT,
              help =
                  "The columns to return, separated by commas. * is every column. Columns of related tables"
                      + " can be asked for as PostgREST does: *,author(name). May use {{path}}.")
          String columns,
      @Field(
              label = "Filters",
              kind = FieldKind.ROWS,
              showWhen = "operation=" + SELECT + "|" + UPDATE + "|" + DELETE,
              help =
                  "Only the rows where all of these hold (update rows and delete rows need at least one). A"
                      + " column is a column's name; a JSON column's key is written data->>key. The value may"
                      + " use {{path}}. 'is one of' takes values separated by commas. 'is like' uses % for"
                      + " any text. 'as PostgREST writes it' takes the whole condition as the value, with the"
                      + " column or one of or and: column or, value (a.eq.1,b.gt.5).")
          List<Filter> filters,
      @Field(
              label = "Order",
              kind = FieldKind.ROWS,
              showWhen = "operation=" + SELECT,
              help =
                  "Optional. Sort by these columns, the first first. Several requests read a long list in"
                      + " pages, so give an order that puts every row in one place (a unique column last,"
                      + " such as id) or the pages may repeat or miss a row when rows change meanwhile.")
          List<OrderBy> order,
      @Field(
              label = "Most rows",
              kind = FieldKind.NUMBER,
              defaultValue = "1000",
              showWhen = "operation=" + SELECT,
              help =
                  "The most rows to return, 1 to 10,000. If the table has more, the result says truncated:"
                      + " true (only then). The rows are held in the server's working memory: a result over"
                      + " about 4 MiB is refused in words (ask for fewer rows or fewer columns), never cut.")
          Integer mostRows,
      @Field(
              label = "Rows per request",
              kind = FieldKind.NUMBER,
              defaultValue = "1000",
              showWhen = "operation=" + SELECT,
              help =
                  "How many rows to ask for in one request, 1 to 1,000. A project gives at most 1,000 rows"
                      + " in one answer unless its Max Rows setting is changed: if yours is lower, set this"
                      + " to it, or a long list will end early.")
          Integer pageSize,
      @Field(
              label = "Rows from",
              kind = FieldKind.PATH,
              showWhen = "operation=" + INSERT + "|" + UPDATE + "|" + UPSERT + "|" + CALL,
              help =
                  "Where in the Modcron message the data is. insert rows and upsert rows: an object (one row)"
                      + " or a list of objects, each column named as in the table (empty: payload.rows). update"
                      + " rows: an object of the columns to change (empty: payload.row). call function: an object"
                      + " of arguments by name (empty: payload.args; with nothing there, no arguments). Values are"
                      + " JSON: text, numbers, true/false, null, lists and objects for json and array columns.")
          String data,
      @Field(
              label = "Conflict columns",
              showWhen = "operation=" + UPSERT,
              help =
                  "Optional. The column or columns, separated by commas, that say a row is already there"
                      + " (they must be a unique key). Empty: the table's primary key.")
          String onConflict,
      @Field(
              label = "If the row is there",
              kind = FieldKind.SELECT,
              options = {"update it", "leave it as it is"},
              defaultValue = "\"update it\"",
              showWhen = "operation=" + UPSERT,
              help =
                  "update it: the row's columns are changed to the ones given. leave it as it is: the row"
                      + " is skipped, and left out of the result.")
          String ifThere,
      @Field(
              label = "Return the rows",
              kind = FieldKind.BOOLEAN,
              defaultValue = "true",
              showWhen = "operation=" + INSERT + "|" + UPDATE + "|" + UPSERT + "|" + DELETE,
              help =
                  "On: the rows as they are after the change (an update's and an upsert's changed rows, a"
                      + " delete's removed rows) are in the result. Off: only their count, and the answer is small: the safe"
                      + " choice for big inserts (the rows coming back must fit the server's working memory). The"
                      + " table's policies"
                      + " may let a key change rows without letting it read them back; then turn it off).")
          Boolean returnRows,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help =
                  "Where the result is written: {rows, count, truncated} for select rows, {rows, count} for the"
                      + " changes (rows only when Return the rows is on), and the function's own answer for call"
                      + " function. Must be under payload. When simulated, what would be sent.")
          String resultPath) {}

  /** One condition on a column. */
  public record Filter(
      @Field(label = "Column", required = true, help = "The column's name.") String column,
      @Field(
              label = "Operator",
              kind = FieldKind.SELECT,
              required = true,
              options = {
                "equals",
                "does not equal",
                "is greater than",
                "is at least",
                "is less than",
                "is at most",
                "is like",
                "is like, ignoring case",
                "is null",
                "is not null",
                "is one of",
                "is not one of",
                "contains",
                "is contained in",
                "as PostgREST writes it"
              },
              defaultValue = "\"equals\"",
              help = "How the column is compared with the value.")
          String operator,
      @Field(
              label = "Value",
              templates = true,
              help =
                  "What to compare with (not used by is null and is not null). May use {{path}}. Text,"
                      + " numbers and true/false are written as they are; for contains and is contained in"
                      + " an array is {a,b} and a JSON value is {\"key\":1}.")
          String value) {}

  /** One column to order by. */
  public record OrderBy(
      @Field(label = "Column", required = true, help = "The column's name.") String column,
      @Field(
              label = "Direction",
              kind = FieldKind.SELECT,
              options = {"ascending", "descending"},
              defaultValue = "\"ascending\"",
              help = "Smallest first, or largest first.")
          String direction,
      @Field(
              label = "Empty values",
              kind = FieldKind.SELECT,
              options = {"as the database does", "first", "last"},
              defaultValue = "\"as the database does\"",
              help = "Where rows with no value (null) go.")
          String empty) {}

  private volatile SupabaseApi api;
  private volatile boolean alarmRaised;

  /**
   * Makes the project's client. A service that is missing or whose key is not usable does not stop
   * the node: each Modcron message then goes to the error output saying so.
   */
  @Override
  public void start(NodeHost<Config> host) {
    try {
      api = SupabaseApi.of(host, host.config().project());
    } catch (NodeError e) {
      host.alarm(e.getMessage());
      host.log().error(e.getMessage());
    }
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
    String op = Support.blank(c.operation()) ? SELECT : c.operation();
    if (!OPERATIONS.contains(op)) {
      problems.add(Problem.error("operation", "Not one of: " + String.join(", ", OPERATIONS) + "."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    Support.checkTemplate("table", c.table(), problems);
    Support.checkTemplate("function", c.function(), problems);
    Support.checkTemplate("columns", c.columns(), problems);
    if (!Support.blank(c.data()) && !Path.isValid(c.data().strip())) {
      problems.add(Problem.error("data", "Not a valid path."));
    }
    if (c.mostRows() != null && (c.mostRows() < 1 || c.mostRows() > MOST_ROWS)) {
      problems.add(Problem.error("mostRows", "From 1 to " + String.format("%,d", MOST_ROWS) + " rows."));
    }
    if (c.pageSize() != null && (c.pageSize() < 1 || c.pageSize() > PAGE)) {
      problems.add(Problem.error("pageSize", "From 1 to " + String.format("%,d", PAGE) + " rows."));
    }
    boolean filtered = false;
    if (c.filters() != null) {
      for (Filter f : c.filters()) {
        if (f == null || Support.blank(f.column())) {
          problems.add(Problem.error("filters", "A filter needs the name of a column."));
          continue;
        }
        filtered = true;
        if (!Support.blank(f.operator()) && !OPERATORS.contains(f.operator())) {
          problems.add(Problem.error("filters", "Not an operator: " + Support.cut(f.operator(), 40) + "."));
        }
        Support.checkTemplate("filters", f.value(), problems);
      }
    }
    if ((op.equals(UPDATE) || op.equals(DELETE)) && !filtered) {
      problems.add(
          Problem.error(
              "filters",
              op + " needs at least one filter: without one it would change every row. To match every"
                  + " row, filter on a column that is never null with 'is not null'."));
    }
    if (c.order() != null) {
      for (OrderBy o : c.order()) {
        if (o == null || Support.blank(o.column())) {
          problems.add(Problem.error("order", "An order needs the name of a column."));
        }
      }
    }
    return problems;
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    Config c = host.config();
    String op = Support.blank(c.operation()) ? SELECT : c.operation();
    // A key changed on the running service (a secret: no deploy, so no restart) is used from this
    // message on. The service gone, or its key unusable, is said in words.
    SupabaseApi a = SupabaseApi.current(api, host, c.project());
    if (a != api) {
      boolean wasBroken = api == null;
      api = a;
      if (wasBroken) {
        host.clearAlarm(); // the service has a usable key now
      }
    }
    Message out;
    try {
      out =
          switch (op) {
            case SELECT -> select(in, host, a);
            case INSERT, UPSERT -> insert(in, host, a, op);
            case UPDATE -> update(in, host, a);
            case DELETE -> delete(in, host, a);
            case CALL -> call(in, host, a);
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
      host.clearAlarm(); // Supabase took the key after all
    }
    return Outputs.to("out", out);
  }

  // ---------------------------------------------------------------- filters

  /** A filter's PostgREST parameter: its column and "operator.value". */
  static String[] filter(Filter f, Message in) throws NodeError {
    String column = f.column().strip();
    String op = Support.blank(f.operator()) ? "equals" : f.operator();
    boolean noValue = op.equals("is null") || op.equals("is not null");
    String value = noValue ? "" : Support.render(f.value(), in);
    return switch (op) {
      case "equals" -> new String[] {column, "eq." + value};
      case "does not equal" -> new String[] {column, "neq." + value};
      case "is greater than" -> new String[] {column, "gt." + value};
      case "is at least" -> new String[] {column, "gte." + value};
      case "is less than" -> new String[] {column, "lt." + value};
      case "is at most" -> new String[] {column, "lte." + value};
      case "is like" -> new String[] {column, "like." + value};
      case "is like, ignoring case" -> new String[] {column, "ilike." + value};
      case "is null" -> new String[] {column, "is.null"};
      case "is not null" -> new String[] {column, "not.is.null"};
      case "is one of" -> new String[] {column, "in." + list(value, column)};
      case "is not one of" -> new String[] {column, "not.in." + list(value, column)};
      case "contains" -> new String[] {column, "cs." + value};
      case "is contained in" -> new String[] {column, "cd." + value};
      case "as PostgREST writes it" -> {
        if (value.isBlank()) {
          throw new NodeError("The filter on " + column + " has no condition written in its value");
        }
        yield new String[] {column, value.strip()};
      }
      default -> throw new NodeError("The filter on " + column + " has an operator that is not known: " + Support.cut(op, 40));
    };
  }

  /** "(a,b,c)" from values separated by commas; a value with a comma, a bracket or a quote in it is quoted. */
  static String list(String values, String column) throws NodeError {
    if (values.isBlank()) {
      throw new NodeError("The filter on " + column + " 'is one of' has no values");
    }
    List<String> parts = new ArrayList<>();
    for (String v : values.split(",", -1)) {
      String t = v.strip();
      if (t.matches(".*[(),\"\\\\:].*") || t.isEmpty()) {
        t = "\"" + t.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
      }
      parts.add(t);
    }
    return "(" + String.join(",", parts) + ")";
  }

  private List<String[]> filters(Message in, Config c) throws NodeError {
    List<String[]> params = new ArrayList<>();
    if (c.filters() != null) {
      for (Filter f : c.filters()) {
        if (f != null && !Support.blank(f.column())) {
          params.add(filter(f, in));
        }
      }
    }
    return params;
  }

  private List<String[]> requiredFilters(Message in, Config c, String op) throws NodeError {
    List<String[]> params = filters(in, c);
    if (params.isEmpty()) {
      throw new NodeError(
          "There is no filter: "
              + op
              + " without one would change every row. Add a filter (such as id equals {{payload.id}})");
    }
    return params;
  }

  // ---------------------------------------------------------------- select

  private Message select(Message in, NodeHost<Config> host, SupabaseApi a) throws Exception {
    Config c = host.config();
    String table = Support.required(c.table(), in, "table");
    String path = SupabaseApi.tablePath(table);
    int most = c.mostRows() == null ? DEFAULT_ROWS : c.mostRows();
    if (most < 1 || most > MOST_ROWS) {
      throw new NodeError("Most rows must be from 1 to " + String.format("%,d", MOST_ROWS));
    }
    int perRequest = c.pageSize() == null ? PAGE : c.pageSize();
    if (perRequest < 1 || perRequest > PAGE) {
      throw new NodeError("Rows per request must be from 1 to " + String.format("%,d", PAGE));
    }
    boolean simulated = a.simulating();
    if (simulated) {
      most = Math.min(most, PREVIEW_ROWS);
    }
    List<String[]> fixed = new ArrayList<>();
    String columns = Support.text(c.columns(), in);
    fixed.add(new String[] {"select", columns.isEmpty() ? "*" : columns});
    fixed.addAll(filters(in, c));
    String order = order(c);
    if (!order.isEmpty()) {
      fixed.add(new String[] {"order", order});
    }
    ArrayNode rows = Support.F.arrayNode();
    boolean truncated = false;
    long chars = 0;
    int size = perRequest;
    try (MemoryLease lease = host.memory().reserve(1024)) {
      while (true) {
        int want = Math.min(size, most + 1 - rows.size()); // one more than asked for tells there is more
        List<String[]> params = new ArrayList<>(fixed);
        params.add(new String[] {"limit", Integer.toString(want)});
        params.add(new String[] {"offset", Integer.toString(rows.size())});
        if (!rows.isEmpty()) {
          // Rows are already held: never wait for room to read more (two selects each holding rows and waiting for
          // the other's would stall for the whole time limit). Room for the page is found at once, or fewer rows are
          // asked for, or the select is refused in words naming how much it holds.
          long perRow = Math.max(1, chars / rows.size());
          long pageBytes = perRow * want;
          try (MemoryLease room = host.memory().reserve(MemoryEstimate.bytes(pageBytes) + MemoryEstimate.jsonText(pageBytes))) {
            // given back at once: the read takes it, as the kit's reading of the page reserves
          } catch (Overloaded busy) {
            if (size > 1) {
              size = Math.max(1, size / 2);
              continue;
            }
            throw new NodeError(
                "The select holds "
                    + Support.count(rows.size(), "row")
                    + " ("
                    + Support.mib(chars)
                    + " of text) and the server has no working memory for the next page now ("
                    + busy.getMessage()
                    + "). Nothing was changed: ask for fewer rows (Most rows) or fewer columns (Columns), or select again when"
                    + " other nodes have finished",
                busy);
          }
        }
        JsonNode page;
        long[] bytes = {0};
        try {
          page = a.rows(path, params, c.schema(), bytes);
        } catch (CallFailed f) {
          if (f.kind() != CallFailed.Kind.TOO_LARGE) {
            throw f;
          }
          if (size <= 1) {
            throw new NodeError(
                "A single row is larger than the answer cap ("
                    + Support.mib(KitHttp.DEFAULT_ANSWER_CAP)
                    + "): ask for fewer columns",
                f);
          }
          size = Math.max(1, size / 2);
          continue;
        } catch (Overloaded busy) {
          // Short of working memory for a page this size (other nodes hold it): ask for half as many rows.
          if (size <= 1) {
            throw busy;
          }
          size = Math.max(1, size / 2);
          continue;
        }
        if (!page.isArray()) {
          throw new NodeError("Supabase answered with " + kind(page) + " where a list of rows was expected");
        }
        chars += bytes[0];
        if (chars > BODY_CHARS) {
          throw new NodeError(
              "The rows are over "
                  + Support.mib(BODY_CHARS)
                  + " after "
                  + Support.count(rows.size() + page.size(), "row")
                  + ", more than a node holds in working memory: ask for fewer rows (Most rows), fewer"
                  + " columns (Columns) or a narrower filter, and read the rest in a second step");
        }
        lease.grow(MemoryEstimate.jsonText(bytes[0]));
        for (JsonNode r : page) {
          if (rows.size() >= most) {
            truncated = true;
            break;
          }
          rows.add(r);
        }
        if (truncated || page.size() < want) {
          break; // enough, or a page that is not full: the end
        }
      }
    }
    ObjectNode result = Support.F.objectNode();
    result.set("rows", rows);
    result.put("count", rows.size());
    result.put("truncated", truncated);
    if (simulated) {
      result.put("simulated", true);
    }
    return Support.write(in, c.resultPath(), result);
  }

  private static String order(Config c) {
    List<String> parts = new ArrayList<>();
    if (c.order() != null) {
      for (OrderBy o : c.order()) {
        if (o != null && !Support.blank(o.column())) {
          StringBuilder b = new StringBuilder(o.column().strip());
          b.append("descending".equals(o.direction()) ? ".desc" : ".asc");
          if ("first".equals(o.empty())) {
            b.append(".nullsfirst");
          } else if ("last".equals(o.empty())) {
            b.append(".nullslast");
          }
          parts.add(b.toString());
        }
      }
    }
    return String.join(",", parts);
  }

  // ---------------------------------------------------------------- insert, upsert

  private Message insert(Message in, NodeHost<Config> host, SupabaseApi a, String op) throws Exception {
    Config c = host.config();
    String table = Support.required(c.table(), in, "table");
    String path = SupabaseApi.tablePath(table);
    JsonNode v = value(in, c.data(), ROWS_PATH);
    List<JsonNode> rows = new ArrayList<>();
    String where = Support.blank(c.data()) ? ROWS_PATH : c.data().strip();
    if (v.isArray()) {
      v.forEach(rows::add);
    } else if (v.isObject()) {
      rows.add(v);
    } else {
      throw new NodeError(where + " must be an object (one row) or a list of objects, not " + kind(v));
    }
    if (rows.isEmpty()) {
      throw new NodeError(where + " is an empty list: there is no row to " + (op.equals(INSERT) ? "insert" : "upsert"));
    }
    int i = 0;
    for (JsonNode r : rows) {
      if (!r.isObject()) {
        throw new NodeError("Item " + i + " of " + where + " must be an object of columns, not " + kind(r));
      }
      if (r.isEmpty() && rows.size() > 1) {
        throw new NodeError("Item " + i + " of " + where + " has no columns (an empty object cannot be sent with others)");
      }
      i++;
    }
    if (rows.size() > MOST_WRITTEN) {
      throw new NodeError(
          String.format("%,d", rows.size())
              + " rows in one go is more than the "
              + String.format("%,d", MOST_WRITTEN)
              + " one request takes: send them in groups (the rows go in one request so that they are made or refused as a whole)");
    }
    boolean upsert = op.equals(UPSERT);
    boolean back = !Boolean.FALSE.equals(c.returnRows());
    List<String[]> params = new ArrayList<>();
    if (upsert && !Support.blank(c.onConflict())) {
      params.add(new String[] {"on_conflict", columnsList(c.onConflict())});
    }
    StringBuilder prefer = new StringBuilder(back ? "return=representation" : "return=minimal");
    prefer.append(",missing=default");
    if (upsert) {
      prefer.append("leave it as it is".equals(c.ifThere()) ? ",resolution=ignore-duplicates" : ",resolution=merge-duplicates");
    }
    ArrayNode body = Support.F.arrayNode();
    rows.forEach(body::add);
    if (a.simulating()) {
      return simulated(in, host, c, op, table, rows.size(), body, params, prefer.toString());
    }
    String text = body.toString();
    if (text.length() > BODY_CHARS) {
      throw new NodeError(
          "The rows are "
              + Support.mib(text.length())
              + ", over the "
              + Support.mib(BODY_CHARS)
              + " one request takes: send fewer rows at a time");
    }
    KitRequest request;
    try (MemoryLease lease = host.memory().reserve(1024)) {
      lease.grow(text.length() * 3L);
      if (back) {
        // The rows come back in the answer: check, before anything is sent, that room for it can be had.
        // (A refusal here means nothing was sent; one after the send says it may have been carried out.)
        try {
          lease.grow(MemoryEstimate.jsonText(text.length()));
        } catch (Overloaded busy) {
          throw new NodeError(
              "Nothing was sent: the server has no working memory to read the rows back for "
                  + Support.count(rows.size(), "row")
                  + " now (" + busy.getMessage() + "). Send fewer rows at a time, or turn 'Return the rows' off",
              busy);
        }
      }
      request = KitRequest.post(path + SupabaseApi.query(params)).json(body);
    }
    SupabaseApi.Changed done = a.change(request, c.schema(), prefer.toString());
    ObjectNode result = changed(done, back, rows.size(), !upsert || !"leave it as it is".equals(c.ifThere()));
    return Support.write(in, c.resultPath(), result);
  }

  /** The result of a change: the rows given back, and their count. */
  private static ObjectNode changed(SupabaseApi.Changed done, boolean back, long sent, boolean countSent) throws NodeError {
    ObjectNode result = Support.F.objectNode();
    if (back) {
      JsonNode b = done.body();
      if (b.isMissingNode() || b.isNull()) {
        b = Support.F.arrayNode();
      }
      if (!b.isArray()) {
        throw new NodeError("Supabase answered with " + kind(b) + " where a list of rows was expected");
      }
      result.set("rows", b);
      result.put("count", b.size());
    } else if (done.count() != null) {
      result.put("count", done.count());
    } else if (countSent) {
      result.put("count", sent);
    } else {
      result.putNull("count");
    }
    return result;
  }

  private Message simulated(
      Message in,
      NodeHost<Config> host,
      Config c,
      String op,
      String target,
      int rows,
      JsonNode body,
      List<String[]> params,
      String prefer)
      throws NodeError {
    ObjectNode p = Support.F.objectNode();
    p.put("simulated", true);
    p.put("operation", op);
    p.put("target", target);
    if (rows >= 0) {
      p.put("rows", rows);
    }
    p.put("address", SupabaseApi.query(params));
    p.put("prefer", prefer);
    if (body != null && body.isArray()) {
      ArrayNode shown = p.putArray("first");
      for (int i = 0; i < Math.min(PREVIEW_ROWS, body.size()); i++) {
        shown.add(body.get(i));
      }
    } else if (body != null) {
      p.set("body", body);
    }
    host.log().info("Simulated: " + op + " on " + target + ", nothing sent");
    return Support.write(in, c.resultPath(), p);
  }

  // ---------------------------------------------------------------- update, delete

  private Message update(Message in, NodeHost<Config> host, SupabaseApi a) throws Exception {
    Config c = host.config();
    String table = Support.required(c.table(), in, "table");
    String path = SupabaseApi.tablePath(table);
    List<String[]> params = requiredFilters(in, c, "an update");
    String where = Support.blank(c.data()) ? ROW_PATH : c.data().strip();
    JsonNode v = value(in, c.data(), ROW_PATH);
    if (!v.isObject()) {
      throw new NodeError(where + " must be an object of the columns to change, not " + kind(v));
    }
    if (v.isEmpty()) {
      throw new NodeError("There are no columns to change in " + where);
    }
    boolean back = !Boolean.FALSE.equals(c.returnRows());
    String prefer = back ? "return=representation" : "return=minimal,count=exact";
    if (a.simulating()) {
      return simulated(in, host, c, UPDATE, table, -1, v, params, prefer);
    }
    return Support.write(in, c.resultPath(), run(KitRequest.patch(path + SupabaseApi.query(params)).json(v), a, c, prefer, back));
  }

  private Message delete(Message in, NodeHost<Config> host, SupabaseApi a) throws Exception {
    Config c = host.config();
    String table = Support.required(c.table(), in, "table");
    String path = SupabaseApi.tablePath(table);
    List<String[]> params = requiredFilters(in, c, "a delete");
    boolean back = !Boolean.FALSE.equals(c.returnRows());
    String prefer = back ? "return=representation" : "return=minimal,count=exact";
    if (a.simulating()) {
      return simulated(in, host, c, DELETE, table, -1, null, params, prefer);
    }
    return Support.write(in, c.resultPath(), run(KitRequest.delete(path + SupabaseApi.query(params)), a, c, prefer, back));
  }

  private ObjectNode run(KitRequest r, SupabaseApi a, Config c, String prefer, boolean back) throws NodeError {
    SupabaseApi.checkQuery(r.path());
    return changed(a.change(r, c.schema(), prefer), back, 0, false);
  }

  // ---------------------------------------------------------------- function

  private Message call(Message in, NodeHost<Config> host, SupabaseApi a) throws Exception {
    Config c = host.config();
    String function = Support.required(c.function(), in, "function");
    String path = SupabaseApi.functionPath(function);
    JsonNode args = Support.F.objectNode();
    String where = Support.blank(c.data()) ? ARGS_PATH : c.data().strip();
    JsonNode v = read(in, where);
    if (v == null) {
      if (!Support.blank(c.data())) {
        throw new NodeError("There is nothing at " + where + " in the Modcron message");
      }
    } else if (!v.isObject()) {
      throw new NodeError(where + " must be an object of arguments by name, not " + kind(v));
    } else {
      args = v;
    }
    if (a.simulating()) {
      return simulated(in, host, c, CALL, function, -1, args, List.of(), "");
    }
    JsonNode answer = a.call(KitRequest.post(path).json(args), c.schema());
    return Support.write(in, c.resultPath(), answer.isMissingNode() ? Support.F.nullNode() : answer);
  }

  // ---------------------------------------------------------------- reading the message

  private static String columnsList(String text) throws NodeError {
    List<String> cols = new ArrayList<>();
    for (String s : text.split(",")) {
      if (!s.isBlank()) {
        cols.add(s.strip());
      }
    }
    if (cols.isEmpty()) {
      throw new NodeError("Conflict columns has no column in it");
    }
    return String.join(",", cols);
  }

  /** The value at the path (or the default), or null if there is none. */
  private static JsonNode read(Message in, String path) throws NodeError {
    JsonNode v;
    try {
      v = Path.parse(path).read(in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path '" + path + "': " + e.getMessage(), e);
    }
    return v == null || v.isMissingNode() || v.isNull() ? null : v;
  }

  private static JsonNode value(Message in, String given, String fallback) throws NodeError {
    String path = Support.blank(given) ? fallback : given.strip();
    JsonNode v = read(in, path);
    if (v == null) {
      throw new NodeError("There is nothing at " + path + " in the Modcron message");
    }
    return v;
  }

  private static String kind(JsonNode v) {
    return v.isString()
        ? "text"
        : v.isNumber() ? "a number" : v.isBoolean() ? "true or false" : v.isArray() ? "a list" : v.isObject() ? "an object" : "nothing";
  }
}
