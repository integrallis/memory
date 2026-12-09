/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.cli;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.provenance.WriteAuthority;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A memory-server reached over HTTP. Responses are the server's envelope, {@code {success, data,
 * error}}; a status is turned into the exit code a script can branch on (403 refused, 404 not
 * found, 409 and 412 conflict, anything else an error), and a body that is not the envelope is an
 * error rather than something to guess at.
 *
 * <p>Every request names the principal the way the server reads it: {@code userId}, {@code
 * namespace} (the tenant) and, for an agent, {@code agentId} (#83, #175). Writes go through {@code
 * /api/v1/memories}, reads by id, versions, listings and the journal through {@code
 * /api/v1/records} and {@code /api/v1/journal}.
 *
 * <p>When a token is available, a request carries it as {@code Authorization: Bearer} if {@link
 * ServerToken#authorizationFor(URI, boolean)}, asked for that request's URI, allows it: a token
 * file the caller did not name goes only to a loopback server, and no token goes over plain http to
 * a non-loopback host without {@code --insecure-token} (#253). Redirects are not followed, so a
 * server cannot send the request, and its token, to another origin; a 3xx is an error naming where
 * it pointed. A 401 is reported as a missing or wrong token, with where the command line looked;
 * the server sends no body with it, and the token itself is never printed (#187).
 */
final class RemoteBackend implements Backend {

  /** The response header naming the admission decision of a store or update. */
  static final String DECISION_HEADER = "Memory-Decision";

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

  private final URI server;
  private final Settings settings;
  private final ServerToken token;
  private final boolean insecureToken;
  private final HttpClient http;
  private final String erasureCredential;
  private final String trustCredential;

  /**
   * The trust credential a remote remember, update or import presents as {@code X-Trust-Credential}
   * (#515 review): read from the environment, never from the command line, so it stays out of shell
   * history and process listings.
   */
  static final String TRUST_CREDENTIAL = "MEMORY_TRUST_CREDENTIAL";

  RemoteBackend(Settings settings, CliEnvironment env, boolean insecureToken) {
    this.settings = Objects.requireNonNull(settings, "settings");
    this.server = settings.server().orElseThrow();
    this.token = ServerToken.resolve(env);
    this.insecureToken = insecureToken;
    this.erasureCredential = env.variables().get(EmbeddedBackend.ERASURE_CREDENTIAL);
    this.trustCredential = env.variables().get(TRUST_CREDENTIAL);
    // NEVER is the client's default too; it is stated because the token's scope depends on it: a
    // followed redirect would carry the Authorization header to whatever origin the server named.
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    // #242 (option C): an embedded policy variable set in this shell is an expectation of the
    // server's policy, checked against its /api/v1/config before the command runs.
    ServerPolicyCheck.check(env.variables(), server, this::reported, env.err());
    // #468: a retrieval setting given in this mode is an expectation of the server, checked alike.
    RetrievalOptions.check(settings, server, this::reported);
  }

  @Override
  public String mode() {
    return "remote";
  }

  @Override
  public String location() {
    return server.toString();
  }

  /**
   * The server's {@code GET /api/v1/config} for this tenant and user, which adds the scope's own
   * construction ({@code scopeConstruction.*}) to the server-wide settings.
   */
  @Override
  public SortedMap<String, String> reported() {
    var data =
        send(
                "GET",
                "/api/v1/config?namespace="
                    + encode(settings.tenant())
                    + "&userId="
                    + encode(settings.user()),
                null,
                Map.of())
            .data();
    var reported = new TreeMap<String, String>();
    if (data != null && data.isObject()) {
      for (var entry : data.properties()) {
        var value = entry.getValue();
        reported.put(
            entry.getKey(),
            value.isNull() ? null : value.isString() ? value.asString() : value.toString());
      }
    }
    return reported;
  }

  // ------------------------------------------------------------------ the memory verbs

  @Override
  public Written remember(Remember request) {
    var body = principalBody();
    body.put("text", request.text());
    body.put("memoryType", request.type());
    body.put("authority", request.authority().name());
    request.validFrom().ifPresent(at -> body.put("validFrom", at.toString()));
    request.subject().ifPresent(subject -> body.put("subject", subject));
    request.predicate().ifPresent(predicate -> body.put("predicate", predicate));
    return written(send("POST", "/api/v1/memories", body, trustHeaders(Map.of())));
  }

  @Override
  public List<CliRecord> recall(Recall request) {
    settings.requireRetrieval();
    return records(send("POST", "/api/v1/memories/search", searchBody(request), Map.of()).data());
  }

  /** {@code POST /api/v1/memories/search} with {@code explain: true} (#71). */
  @Override
  public List<Explained> recallExplained(Recall request) {
    settings.requireRetrieval();
    var body = searchBody(request);
    body.put("explain", true);
    var explained = new ArrayList<Explained>();
    var data = send("POST", "/api/v1/memories/search", body, Map.of()).data();
    if (data != null) {
      for (var node : data) {
        @SuppressWarnings("unchecked")
        Map<String, Object> explain = JSON.convertValue(node.path("explain"), Map.class);
        explained.add(
            new Explained(CliRecord.fromServer(node), explain == null ? Map.of() : explain));
      }
    }
    return explained;
  }

  private Map<String, Object> searchBody(Recall request) {
    var body = principalBody();
    body.put("query", request.query());
    body.put("limit", request.k());
    request.type().ifPresent(type -> body.put("memoryType", type));
    request.asOf().ifPresent(at -> body.put("validAt", at.toString()));
    request.knownAt().ifPresent(at -> body.put("knownAt", at.toString()));
    body.put("touch", request.touch());
    return body;
  }

  @Override
  public Optional<CliRecord> get(String id) {
    try {
      return Optional.of(
          CliRecord.fromServer(
              send("GET", "/api/v1/records/" + encode(id) + principalQuery(), null, Map.of())
                  .data()));
    } catch (CliException missing) {
      if (missing.exitCode() == ExitCode.NOT_FOUND) {
        return Optional.empty();
      }
      throw missing;
    }
  }

  @Override
  public List<CliRecord> versions(String id) {
    try {
      return records(
          send(
                  "GET",
                  "/api/v1/records/" + encode(id) + "/versions" + principalQuery(),
                  null,
                  Map.of())
              .data());
    } catch (CliException missing) {
      if (missing.exitCode() == ExitCode.NOT_FOUND) {
        return List.of();
      }
      throw missing;
    }
  }

  @Override
  public List<CliRecord> records(Optional<Instant> since) {
    var query = principalQuery() + since.map(at -> "&since=" + encode(at.toString())).orElse("");
    return records(send("GET", "/api/v1/records" + query, null, Map.of()).data());
  }

  /** {@code PUT /api/v1/memories/{type}/{id}}, after reading the type the path needs. */
  @Override
  public Written update(
      String id, String text, WriteAuthority authority, Optional<String> ifMatch) {
    var existing = get(id).orElseThrow(() -> CliException.notFound("no memory " + id));
    var body = principalBody();
    body.put("text", text);
    body.put("memoryType", existing.type());
    body.put("authority", authority.name());
    return written(
        send(
            "PUT",
            "/api/v1/memories/" + encode(existing.type()) + "/" + encode(id),
            body,
            trustHeaders(ifMatchHeader(ifMatch))));
  }

  /** {@code DELETE /api/v1/memories/{type}/{id}}: a RETRACTED claim, history kept. */
  @Override
  public CliRecord retract(String id, Optional<String> ifMatch) {
    var existing = get(id).orElseThrow(() -> CliException.notFound("no memory " + id));
    send(
        "DELETE",
        "/api/v1/memories/" + encode(existing.type()) + "/" + encode(id) + principalQuery(),
        null,
        ifMatchHeader(ifMatch));
    return get(id).orElseThrow(() -> CliException.notFound("no memory " + id));
  }

  @Override
  public Optional<List<AdmissionJournal.Entry>> journal() {
    Answer answer;
    try {
      answer = send("GET", "/api/v1/journal" + principalQuery(), null, Map.of());
    } catch (CliException refused) {
      // 409 here is the server saying it keeps no journal, not a conflict.
      if (refused.exitCode() == ExitCode.CONFLICT) {
        return Optional.empty();
      }
      throw refused;
    }
    var entries = new ArrayList<AdmissionJournal.Entry>();
    for (var line : answer.data()) {
      entries.add(AdmissionJournal.Entry.parse(line.asString()));
    }
    return Optional.of(entries);
  }

  // ------------------------------------------------------------------ OKF interchange (#19, #20)

  /** {@code GET /api/v1/okf/export}: the bundle as {@code files}, path to text. */
  @Override
  public SortedMap<String, String> exportOkf() {
    var data = send("GET", "/api/v1/okf/export" + principalQuery(), null, Map.of()).data();
    var files = new TreeMap<String, String>();
    var listed = data == null ? null : data.get("files");
    if (listed != null) {
      for (var entry : listed.properties()) {
        files.put(entry.getKey(), entry.getValue().asString());
      }
    }
    return files;
  }

  /**
   * {@code POST /api/v1/okf/import}: the bundle's files, read as the importer reads a directory
   * (Markdown, dot files skipped), sent as {@code files}.
   */
  @Override
  public Map<String, Object> importOkf(java.nio.file.Path bundle) {
    if (!java.nio.file.Files.isDirectory(bundle)) {
      throw CliException.notFound("no OKF bundle directory at " + bundle);
    }
    var body = principalBody();
    body.put("files", com.integrallis.memory.core.okf.OkfBundle.files(bundle));
    return fields(send("POST", "/api/v1/okf/import", body, trustHeaders(Map.of())).data());
  }

  // ------------------------------------------------------------------ projection (#15)

  /**
   * {@code POST /api/v1/projection/sync} with the directory's files, then the directory written
   * back as the server answers it: each file it returns written, each projection file it does not
   * return removed. The server reads nothing of this machine but what is sent.
   *
   * <p>The server counts a missing file as deleted when the {@code index.md} it is sent lists it,
   * so the index lines sent are only those naming a file this machine's last sync wrote (#623,
   * {@code RenderState}): a committed or forged line is not sent, and with no local state (a fresh
   * clone) no deletion is counted. The answer is then recorded as the new local state.
   */
  @Override
  public Map<String, Object> syncProjection(java.nio.file.Path dir, boolean allowMassRetract) {
    var body = principalBody();
    if (allowMassRetract) {
      body.put("allowMassRetract", true);
    }
    var sent = ProjectionFiles.read(dir);
    java.util.Optional<java.util.Set<String>> state;
    try {
      state = com.integrallis.memory.core.projection.RenderState.read(dir);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("cannot read the render state in " + dir, e);
    }
    body.put(
        "files", com.integrallis.memory.core.projection.RenderState.restrictIndexes(sent, state));
    var data = send("POST", "/api/v1/projection/sync", body, Map.of()).data();
    var after = new java.util.TreeMap<String, String>();
    data.get("files").properties().forEach(e -> after.put(e.getKey(), e.getValue().asString()));
    ProjectionFiles.mirror(dir, after, sent);
    try {
      com.integrallis.memory.core.projection.RenderState.record(dir, after.keySet(), sent);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException("cannot record the render state in " + dir, e);
    }
    var fields = new LinkedHashMap<String, Object>();
    fields.put("changes", JSON.treeToValue(data.get("changes"), List.class));
    return fields;
  }

  // ------------------------------------------------------------------ scoped forget (#85)

  /** {@code POST /api/v1/memories/forget/preview}, as the user: the route takes no agent. */
  @Override
  public Map<String, Object> forgetPreview(ForgetQuery query) {
    if (query.query().isPresent()) {
      // --query selects by recall (#85), so it is a command that recalls (review of #671).
      settings.requireRetrieval();
    }
    var body = userBody();
    query.type().ifPresent(type -> body.put("type", type));
    query.predicate().ifPresent(predicate -> body.put("predicate", predicate));
    query.from().ifPresent(from -> body.put("from", from.toString()));
    query.to().ifPresent(to -> body.put("to", to.toString()));
    query.query().ifPresent(text -> body.put("query", text));
    query.limit().ifPresent(limit -> body.put("limit", limit));
    var data = send("POST", "/api/v1/memories/forget/preview", body, Map.of()).data();
    return Backend.previewFields(
        data.get("previewId").asString(),
        data.get("selector").asString(),
        texts(data.get("ids")),
        data.get("total").asInt(),
        data.get("state").asString(),
        instantText(data.get("at")),
        texts(data.get("derived")));
  }

  /** {@code POST /api/v1/memories/forget/apply}, citing the preview this backend took. */
  @Override
  public Map<String, Object> forgetApply(
      String previewId,
      Optional<List<String>> ids,
      WriteAuthority authority,
      Optional<String> reason) {
    var body = userBody();
    body.put("previewId", previewId);
    body.put("authority", authority.name());
    ids.ifPresent(list -> body.put("ids", list));
    reason.ifPresent(why -> body.put("reason", why));
    var data = send("POST", "/api/v1/memories/forget/apply", body, Map.of()).data();
    return Backend.certificateFields(
        data.get("previewId").asString(),
        data.get("selector").asString(),
        data.get("authority").asString(),
        data.get("issuedBy").asString(),
        data.get("reason").asString(),
        data.get("state").asString(),
        texts(data.get("forgotten")),
        instantText(data.get("at")),
        texts(data.get("derived")));
  }

  // ------------------------------------------------------------------ erasure (#317)

  /**
   * {@code POST /api/v1/admin/erasure} for the user's segment. The credential in {@value
   * EmbeddedBackend#ERASURE_CREDENTIAL} goes as {@code X-Erasure-Credential} under the API token's
   * transport rule: to a loopback or https server, or over plain http with {@code
   * --insecure-token}. A disabled route answers 404 with no body, reported as not found.
   */
  @Override
  public Map<String, Object> erase(Erase request) {
    var body = new LinkedHashMap<String, Object>();
    body.put("tenantId", settings.tenant());
    body.put("subjectId", settings.user());
    body.put("requestId", request.requestId());
    body.put("issuedBy", request.issuedBy());
    body.put("confirmSegment", request.confirmSegment());
    body.put("dryRun", request.dryRun());
    var response = exchange("POST", "/api/v1/admin/erasure", body, erasureHeaders());
    return fields(answer(erasureRoute(response, "nothing was erased")).data());
  }

  /** {@code GET /api/v1/admin/erasure/{requestId}} for the user's segment, with the credential. */
  @Override
  public Map<String, Object> erasureStatus(String requestId) {
    var response =
        exchange(
            "GET",
            "/api/v1/admin/erasure/"
                + encode(requestId)
                + "?tenantId="
                + encode(settings.tenant())
                + "&subjectId="
                + encode(settings.user()),
            null,
            erasureHeaders());
    return fields(answer(erasureRoute(response, "no status to read")).data());
  }

  /**
   * A disabled erasure route does not exist on the server, so it answers 404 as any unknown path
   * does: with no memory-server envelope (the servlet container's error body, or none). That is
   * reported as not found, saying why. The enabled route's own 404s (an unknown request id) carry
   * the envelope and are reported as the server wrote them.
   */
  private HttpResponse<String> erasureRoute(HttpResponse<String> response, String consequence) {
    if (response.statusCode() == 404 && !isEnvelope(response.body())) {
      throw CliException.notFound(
          "memory-server at "
              + server
              + " has erasure disabled (memory.server.erasure.enabled); "
              + consequence);
    }
    return response;
  }

  /** Whether a body is memory-server's {@code {success, data, error}} envelope. */
  private static boolean isEnvelope(String body) {
    try {
      var tree = JSON.readTree(body);
      return tree != null && tree.isObject() && tree.has("success");
    } catch (JacksonException notJson) {
      return false;
    }
  }

  /**
   * {@code headers} with the trust credential added as X-Trust-Credential when {@value
   * #TRUST_CREDENTIAL} is set, under the API token's transport rule (#515 review).
   */
  private Map<String, String> trustHeaders(Map<String, String> headers) {
    var credential = trustCredential;
    if (credential == null || credential.isBlank()) {
      return headers;
    }
    requireSafeTransport("the trust credential");
    var out = new LinkedHashMap<String, String>(headers);
    out.put("X-Trust-Credential", credential);
    return out;
  }

  /** Refuses to send {@code what} over plain http to a host that is not loopback. */
  private void requireSafeTransport(String what) {
    var target = URI.create(server + "/api/v1/");
    var scheme = target.getScheme() == null ? "" : target.getScheme();
    if (!ServerToken.isLoopback(target) && !scheme.equalsIgnoreCase("https") && !insecureToken) {
      throw new CliException(
          ExitCode.INSECURE_TRANSPORT,
          "not sending "
              + what
              + " to "
              + server
              + ": it is plain http to a host that is not loopback. Use the server's https URL,"
              + " or pass --insecure-token to send it anyway. Nothing was sent");
    }
  }

  /** The erasure credential as X-Erasure-Credential, under the API token's transport rule. */
  private Map<String, String> erasureHeaders() {
    var headers = new LinkedHashMap<String, String>();
    var credential = erasureCredential;
    if (credential != null && !credential.isBlank()) {
      var target = URI.create(server + "/api/v1/admin/erasure");
      var scheme = target.getScheme() == null ? "" : target.getScheme();
      if (!ServerToken.isLoopback(target) && !scheme.equalsIgnoreCase("https") && !insecureToken) {
        throw new CliException(
            ExitCode.INSECURE_TRANSPORT,
            "not sending the erasure credential to "
                + server
                + ": it is plain http to a host that is not loopback. Use the server's https URL,"
                + " or pass --insecure-token to send it anyway. Nothing was sent");
      }
      headers.put("X-Erasure-Credential", credential);
    }
    return headers;
  }

  /** The user's principal fields, without an agent: forget and erasure act for the user. */
  private Map<String, Object> userBody() {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", settings.user());
    body.put("namespace", settings.tenant());
    return body;
  }

  private static List<String> texts(JsonNode array) {
    var out = new ArrayList<String>();
    if (array != null) {
      array.forEach(node -> out.add(node.asString()));
    }
    return out;
  }

  /** An instant as the server wrote it: an ISO string, or anything else as its JSON text. */
  private static String instantText(JsonNode node) {
    return node == null || node.isNull()
        ? null
        : node.isString() ? node.asString() : node.toString();
  }

  /** A JSON object as ordered fields: strings, numbers, booleans, nulls, lists and maps. */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> fields(JsonNode object) {
    return object == null || !object.isObject()
        ? new LinkedHashMap<>()
        : JSON.treeToValue(object, LinkedHashMap.class);
  }

  // ------------------------------------------------------------------ task scopes (#292)

  /** {@code POST /api/v1/tasks}. */
  @Override
  public TaskBegun beginTask(TaskBegin request) {
    if (request.contextQuery().isPresent()) {
      settings.requireRetrieval();
    }
    var body = principalBody();
    request.parent().ifPresent(parent -> body.put("parentTaskId", parent));
    request
        .contextQuery()
        .ifPresent(
            query -> {
              body.put("contextQuery", query);
              body.put("contextLimit", request.contextLimit());
            });
    request.onUnsettled().ifPresent(rule -> body.put("onUnsettled", rule));
    var data = send("POST", "/api/v1/tasks", body, Map.of()).data();
    return new TaskBegun(
        data.get("taskId").asString(),
        optionalText(data, "parentTaskId"),
        records(data.get("context")));
  }

  /** {@code POST /api/v1/tasks/{id}/notes}. */
  @Override
  public TaskNoted noteTask(String taskId, String text, String type) {
    var body = principalBody();
    body.put("text", text);
    body.put("memoryType", type);
    var data = send("POST", "/api/v1/tasks/" + encode(taskId) + "/notes", body, Map.of()).data();
    return new TaskNoted(
        data.get("taskId").asString(), data.get("noteId").asString(), data.get("staged").asInt());
  }

  /** {@code POST /api/v1/tasks/{id}/end}. */
  @Override
  public TaskEnded endTask(TaskEnd request) {
    var body = principalBody();
    request.outcome().ifPresent(outcome -> body.put("outcome", outcome));
    request.reason().ifPresent(reason -> body.put("reason", reason));
    request.authority().ifPresent(authority -> body.put("authority", authority.name()));
    request.command().ifPresent(command -> body.put("command", command));
    request.exitCode().ifPresent(code -> body.put("exitCode", code));
    request.reportHash().ifPresent(hash -> body.put("reportHash", hash));
    var data =
        send("POST", "/api/v1/tasks/" + encode(request.taskId()) + "/end", body, Map.of()).data();
    return new TaskEnded(
        data.get("taskId").asString(),
        optionalText(data, "parentTaskId").orElse(null),
        data.get("outcome").asString(),
        data.get("settlement").asString(),
        data.get("staged").asInt(),
        data.get("promoted").asInt(),
        data.get("duplicates").asInt(),
        data.get("refused").asInt(),
        data.get("leftStanding").asInt(),
        data.get("queuedForReview").asInt(),
        data.get("merged").asInt(),
        data.get("discarded").asInt(),
        optionalText(data, "authority").orElse(null),
        data.get("outcomeGate").asBoolean(),
        data.get("gateRefused").asBoolean(),
        data.get("reason").asString());
  }

  /** {@code GET /api/v1/tasks/{id}}. */
  @Override
  public TaskStatusView taskStatus(String taskId) {
    var data =
        send("GET", "/api/v1/tasks/" + encode(taskId) + principalQuery(), null, Map.of()).data();
    var children = new java.util.ArrayList<Map<String, Object>>();
    var listed = data.get("children");
    if (listed != null) {
      for (var child : listed) {
        children.add(
            TaskStatusView.child(
                child.get("taskId").asString(),
                child.get("state").asString(),
                optionalText(child, "outcome").orElse(null)));
      }
    }
    return new TaskStatusView(
        data.get("taskId").asString(),
        optionalText(data, "parentTaskId").orElse(null),
        data.get("state").asString(),
        data.get("staged").asInt(),
        children,
        optionalText(data, "outcome").orElse(null),
        optionalText(data, "settlement").orElse(null),
        optionalText(data, "reason").orElse(null));
  }

  private static Optional<String> optionalText(JsonNode node, String field) {
    var value = node.get(field);
    return value == null || value.isNull() ? Optional.empty() : Optional.of(value.asString());
  }

  @Override
  public void close() {
    http.close();
  }

  // ------------------------------------------------------------------ HTTP

  private Map<String, Object> principalBody() {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", settings.user());
    body.put("namespace", settings.tenant());
    settings.agent().ifPresent(agent -> body.put("agentId", agent));
    return body;
  }

  private String principalQuery() {
    return "?userId="
        + encode(settings.user())
        + "&namespace="
        + encode(settings.tenant())
        + settings.agent().map(agent -> "&agentId=" + encode(agent)).orElse("");
  }

  private static Map<String, String> ifMatchHeader(Optional<String> ifMatch) {
    return ifMatch.map(hash -> Map.of("If-Match", "\"" + hash + "\"")).orElse(Map.of());
  }

  private static List<CliRecord> records(JsonNode data) {
    var records = new ArrayList<CliRecord>();
    if (data != null) {
      for (var node : data) {
        records.add(CliRecord.fromServer(node));
      }
    }
    return records;
  }

  /** The decision header and the memory the write answered with. */
  private static Written written(Answer answer) {
    return new Written(
        answer.header(DECISION_HEADER).orElse("UNREPORTED"), CliRecord.fromServer(answer.data()));
  }

  /** A successful response's {@code data} and its headers. */
  private record Answer(JsonNode data, HttpResponse<String> response) {
    Optional<String> header(String name) {
      return response.headers().firstValue(name);
    }
  }

  private Answer send(
      String method, String pathAndQuery, Map<String, Object> body, Map<String, String> headers) {
    return answer(exchange(method, pathAndQuery, body, headers));
  }

  /** Sends one request and answers the raw response, before any status is interpreted. */
  private HttpResponse<String> exchange(
      String method, String pathAndQuery, Map<String, Object> body, Map<String, String> headers) {
    var target = URI.create(server + pathAndQuery);
    var builder =
        HttpRequest.newBuilder(target)
            .timeout(REQUEST_TIMEOUT)
            .header("Accept", "application/json");
    token
        .authorizationFor(target, insecureToken)
        .ifPresent(value -> builder.header("Authorization", value));
    headers.forEach(builder::header);
    if (body == null) {
      builder.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      builder
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }
    HttpResponse<String> response;
    try {
      response =
          http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (ConnectException | HttpTimeoutException e) {
      throw new CliException(
          ExitCode.ERROR, "cannot reach memory-server at " + server + ": " + describe(e), e);
    } catch (IOException e) {
      throw new CliException(
          ExitCode.ERROR, "request to memory-server at " + server + " failed: " + describe(e), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new CliException(ExitCode.ERROR, "interrupted while calling " + server, e);
    }
    return response;
  }

  /** A response's {@code data}, or the failure its status and envelope describe. */
  private Answer answer(HttpResponse<String> response) {
    var status = response.statusCode();
    if (status == 401) {
      throw new CliException(
          ExitCode.ERROR,
          "memory-server at "
              + server
              + " answered HTTP 401: it requires its API token, and "
              + token
                  .withheldFrom(server)
                  .orElseGet(
                      () ->
                          token.token().isPresent()
                              ? "the one sent (from " + token.source() + ") is not it"
                              : "none was found (" + token.source() + ")")
              + ". Set "
              + ServerToken.TOKEN_VARIABLE
              + ", or "
              + ServerToken.FILE_VARIABLE
              + " to the server's <data-dir>/token");
    }
    if (status >= 300 && status < 400) {
      throw new CliException(
          ExitCode.ERROR,
          "memory-server at "
              + server
              + " answered HTTP "
              + status
              + ", a redirect"
              + response.headers().firstValue("Location").map(to -> " to " + to).orElse("")
              + ". The command line does not follow redirects, so a request and its token go only"
              + " to the server named; point --server at the server itself");
    }
    var envelope = envelopeOf(response);
    if (status >= 200 && status < 300 && envelope.path("success").asBoolean(false)) {
      return new Answer(envelope.get("data"), response);
    }
    var error = envelope.path("error").asString("");
    throw new CliException(
        exitCodeOf(status),
        "memory-server at "
            + server
            + " answered HTTP "
            + status
            + (error.isBlank() ? "" : ": " + error));
  }

  private JsonNode envelopeOf(HttpResponse<String> response) {
    try {
      var tree = JSON.readTree(response.body());
      if (tree != null && tree.isObject() && tree.has("success")) {
        return tree;
      }
    } catch (JacksonException notJson) {
      // reported below with the status, which says more than the parser does
    }
    throw new CliException(
        ExitCode.ERROR,
        server
            + " answered HTTP "
            + response.statusCode()
            + " with a body that is not a memory-server response");
  }

  /** The exit code an unsuccessful HTTP status maps to. */
  static ExitCode exitCodeOf(int status) {
    return switch (status) {
      case 403 -> ExitCode.REFUSED;
      case 404 -> ExitCode.NOT_FOUND;
      case 409, 412 -> ExitCode.CONFLICT;
      default -> ExitCode.ERROR;
    };
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String describe(Exception e) {
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }
}
