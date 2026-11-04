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
package com.integrallis.memory.server;

import com.integrallis.memory.inference.LocalChatModel;
import java.util.Properties;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * The context bound a local generation model is opened under, until the runtime takes one per model
 * (models#357; #201). Remove this class when it does.
 *
 * <p>The pure-Java backend sizes every session for the model's native context unless the JVM
 * property {@value LocalChatModel#MAX_CONTEXT_PROPERTY} is set. Qwen3.5, the default extraction and
 * summarization model, has a 262,144-token native context, and opening it under an 8 GB heap runs
 * out of memory. So when the property is unset the server sets it to {@value #DEFAULT}, the value
 * #134 S1 measured under, and an operator's own setting is left alone.
 *
 * <p>Applied as an {@link EnvironmentPostProcessor}: before the application context exists, so
 * before any bean can open a model. That ordering is what makes it take effect. models v0.5.12
 * reads the property from {@code System.getProperties()} each time a pure-Java model is loaded
 * ({@code PureJavaBackend.load} → {@code PureJavaPlanConfiguration.fromSystemProperties}), and
 * bounds a session to {@code min(native context, property)} ({@code
 * PureJavaBackend.runtimeContextLength}), so models whose native context is already below the bound
 * — the embedder, the cross-encoder — are unaffected.
 */
public final class LocalContextBound implements EnvironmentPostProcessor {

  /** The JVM property, as the runtime names it. */
  public static final String PROPERTY = LocalChatModel.MAX_CONTEXT_PROPERTY;

  /** The bound set when the operator sets none: the value #134 S1 ran with. */
  public static final int DEFAULT = 8192;

  private static volatile Setting installed;

  /**
   * The bound in force and who chose it.
   *
   * @param value the property's value, or empty when unset
   * @param setByServer whether the server set it because the operator had not
   */
  public record Setting(String value, boolean setByServer) {

    /** {@code server-default (models#357)}, {@code operator}, or {@code unset}. */
    public String source() {
      if (setByServer) {
        return "server-default (models#357)";
      }
      return value.isEmpty() ? "unset" : "operator";
    }
  }

  /**
   * Sets the property in {@code properties} to {@value #DEFAULT} when it is absent.
   *
   * @return what is now in force
   */
  public static Setting applyDefault(Properties properties) {
    synchronized (properties) {
      var configured = properties.getProperty(PROPERTY);
      if (configured != null) {
        return new Setting(configured, false);
      }
      properties.setProperty(PROPERTY, Integer.toString(DEFAULT));
      return new Setting(Integer.toString(DEFAULT), true);
    }
  }

  /**
   * The setting this process runs under: the one installed at startup, or what the JVM holds when
   * nothing installed one.
   */
  public static Setting current() {
    var setting = installed;
    if (setting != null) {
      return setting;
    }
    var value = System.getProperty(PROPERTY);
    return new Setting(value == null ? "" : value, false);
  }

  /** Installs the default once per process; a second application context keeps the first answer. */
  static synchronized Setting install() {
    if (installed == null) {
      installed = applyDefault(System.getProperties());
      System.out.println(
          "[memory-server] local context bound: -D"
              + PROPERTY
              + "="
              + installed.value()
              + " ("
              + installed.source()
              + ")");
    }
    return installed;
  }

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    install();
  }
}
