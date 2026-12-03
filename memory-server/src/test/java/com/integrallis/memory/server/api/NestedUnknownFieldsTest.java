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
package com.integrallis.memory.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * Review of #477 (#471): an unknown field inside a nested record is refused whatever holds the
 * record: a record, a {@code List}, a {@code Set}, an array, a {@code Map} with string keys or an
 * {@code Optional}. And a body shape the check cannot descend into is reported, so the route guard
 * in {@code UnknownRequestFieldsHttpTest} can refuse it. Reached by reflection so the test compiles
 * against a build without the generalised check.
 */
class NestedUnknownFieldsTest {

  record Inner(String name) {}

  record Outer(
      Inner one,
      List<Inner> list,
      Set<Inner> set,
      Inner[] array,
      Map<String, Inner> byName,
      Optional<Inner> maybe,
      List<String> tags) {}

  record Unchecked(Map<Inner, String> keyedByRecord, List<?> anything) {}

  private final ObjectMapper json = new ObjectMapper();

  @Test
  void everyContainerOfRecordsIsDescendedInto() throws Exception {
    var body =
        json.readTree(
            """
            {"one": {"name": "a", "nme": 1},
             "list": [{"name": "a"}, {"nam": 2}],
             "set": [{"nmae": 3}],
             "array": [{"name": "a"}, {"name": "b", "x": 4}],
             "byName": {"ana": {"nme": 5}},
             "maybe": {"naem": 6},
             "tags": ["free", "text"]}
            """);
    var unknown = new TreeSet<String>();

    var check =
        BodyFieldsAdvice.class.getDeclaredMethod(
            "unknownIn",
            Class.class,
            tools.jackson.databind.JsonNode.class,
            String.class,
            Set.class);
    check.setAccessible(true);
    check.invoke(null, Outer.class, body, "", unknown);

    assertThat(unknown)
        .containsExactlyInAnyOrder(
            "one.nme", "list[1].nam", "set[0].nmae", "array[1].x", "byName.ana.nme", "maybe.naem");
  }

  @Test
  @SuppressWarnings("unchecked")
  void theSupportedShapesNeedNoGuardAndUnsupportedOnesAreNamed() throws Exception {
    var guard = BodyFieldsAdvice.class.getMethod("uncheckedComponents", Class.class);
    assertThat((List<Object>) guard.invoke(null, Outer.class)).isEmpty();
    assertThat((List<Object>) guard.invoke(null, Unchecked.class))
        .containsExactlyInAnyOrder(
            "Unchecked.keyedByRecord (map keyed by a record)", "Unchecked.anything[] (?)");
  }
}
