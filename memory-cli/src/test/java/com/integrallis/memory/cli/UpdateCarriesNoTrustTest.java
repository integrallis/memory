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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.instruction.InvokeInstruction;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The embedded CLI's {@code update} copied the old version's metadata onto the new text with {@code
 * EngineProvenance.withoutReserved}, so its trust and verification rode onto text nobody checked
 * (#515 review, as PUT did on the server). No CLI class may copy a record's metadata that way: new
 * versions go through {@code EngineProvenance.forNewVersion}, which drops both when the text
 * changes. memory-server's {@code TrustWritePathConformanceTest} holds the same rule there.
 */
class UpdateCarriesNoTrustTest {

  @Test
  void noCliClassCopiesMetadataWithoutDroppingTrust() throws Exception {
    var location =
        Path.of(EmbeddedBackend.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    var found = new TreeSet<String>();
    var classes = 0;
    try (Stream<Path> files = Files.walk(location)) {
      for (var file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
        classes++;
        var model = ClassFile.of().parse(Files.readAllBytes(file));
        for (var method : model.methods()) {
          if (method.code().isEmpty()) {
            continue;
          }
          for (var element : method.code().get()) {
            if (element instanceof InvokeInstruction call
                && call.owner()
                    .asInternalName()
                    .equals("com/integrallis/memory/api/provenance/EngineProvenance")
                && call.name().stringValue().equals("withoutReserved")) {
              found.add(
                  model.thisClass().asInternalName() + "#" + method.methodName().stringValue());
            }
          }
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (RuntimeException e) {
      if (e.getCause() instanceof URISyntaxException) {
        throw new IllegalStateException(e);
      }
      throw e;
    }
    assertThat(classes).as("CLI classes read").isGreaterThan(20);
    assertThat(found).as("copies of a record's metadata that keep trust and verified").isEmpty();
  }
}
