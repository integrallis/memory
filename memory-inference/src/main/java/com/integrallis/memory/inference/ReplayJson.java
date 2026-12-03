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
package com.integrallis.memory.inference;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The chat replay fixture's JSON, over jackson-core's streaming API (already on this module's
 * runtime classpath through ModelJars): values read into plain maps, lists, strings and integers,
 * and the fixture written field by field in the documented order.
 */
final class ReplayJson {

  private static final JsonFactory FACTORY = new JsonFactory();

  private ReplayJson() {}

  /** Parses a document whose root is an object. */
  static Map<String, Object> readObject(String text) throws IOException {
    try (var parser = FACTORY.createParser(text)) {
      if (parser.nextToken() != JsonToken.START_OBJECT) {
        throw new IOException("the root is not a JSON object");
      }
      var value = readObjectBody(parser);
      if (parser.nextToken() != null) {
        throw new IOException("trailing content after the root object");
      }
      return value;
    }
  }

  private static Map<String, Object> readObjectBody(JsonParser parser) throws IOException {
    var out = new LinkedHashMap<String, Object>();
    for (var token = parser.nextToken();
        token != JsonToken.END_OBJECT;
        token = parser.nextToken()) {
      if (token != JsonToken.FIELD_NAME) {
        throw new IOException("expected a field name, found " + token);
      }
      var name = parser.currentName();
      parser.nextToken();
      if (out.put(name, readValue(parser)) != null) {
        throw new IOException("field '" + name + "' appears twice");
      }
    }
    return out;
  }

  private static Object readValue(JsonParser parser) throws IOException {
    var token = parser.currentToken();
    return switch (token) {
      case START_OBJECT -> readObjectBody(parser);
      case START_ARRAY -> {
        var list = new ArrayList<Object>();
        for (var t = parser.nextToken(); t != JsonToken.END_ARRAY; t = parser.nextToken()) {
          list.add(readValue(parser));
        }
        yield list;
      }
      case VALUE_STRING -> parser.getText();
      case VALUE_NUMBER_INT -> parser.getIntValue();
      case VALUE_TRUE -> Boolean.TRUE;
      case VALUE_FALSE -> Boolean.FALSE;
      case VALUE_NULL -> null;
      default -> throw new IOException("unsupported JSON token " + token);
    };
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> object(Object value, String what, Path file) {
    if (value instanceof Map<?, ?> map) {
      return (Map<String, Object>) map;
    }
    throw new IllegalStateException(file + ": '" + what + "' is not an object");
  }

  static List<?> list(Object value, String what, Path file) {
    if (value instanceof List<?> list) {
      return list;
    }
    throw new IllegalStateException(file + ": '" + what + "' is not an array");
  }

  static String string(Map<String, Object> object, String field, Path file) {
    if (object.get(field) instanceof String text) {
      return text;
    }
    throw new IllegalStateException(file + ": field '" + field + "' is missing or not a string");
  }

  /** Writes {@code fixture} pretty-printed, with a trailing newline. */
  static void writeFixture(Writer out, ChatReplay.Fixture fixture) throws IOException {
    try (var json = FACTORY.createGenerator(out)) {
      json.useDefaultPrettyPrinter();
      json.writeStartObject();
      json.writeStringField("format", ChatReplay.FORMAT);
      json.writeNumberField("version", ChatReplay.VERSION);
      json.writeFieldName("model");
      json.writeStartObject();
      json.writeStringField("id", fixture.id());
      json.writeStringField("coordinate", fixture.provenance().coordinate());
      json.writeStringField("artifactSha256", fixture.provenance().artifactSha256());
      json.writeStringField("backend", fixture.provenance().backend());
      json.writeStringField("promptTemplate", fixture.provenance().promptTemplate());
      json.writeEndObject();
      json.writeFieldName("entries");
      json.writeStartArray();
      for (var e : fixture.entries().entrySet()) {
        json.writeStartObject();
        json.writeStringField("key", e.getKey());
        json.writeStringField("system", e.getValue().system());
        json.writeStringField("user", e.getValue().user());
        json.writeNumberField("maxTokens", e.getValue().maxTokens());
        json.writeStringField("response", e.getValue().response());
        json.writeEndObject();
      }
      json.writeEndArray();
      json.writeEndObject();
    }
    out.write('\n');
  }
}
