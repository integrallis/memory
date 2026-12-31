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

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import com.integrallis.memory.inference.ChatReplay;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Chat replay in the server ({@link ChatReplay}): <b>test infrastructure</b>, so an end-to-end test
 * can run the bootJar with a local generation stage (fact extraction, the summarizer) served from a
 * committed fixture instead of model weights, or record that fixture from the real model.
 *
 * <p>{@code memory.server.testing.chat-replay.mode} is {@code off} (the default), {@code record} or
 * {@code replay}, over the fixture directory {@code memory.server.testing.chat-replay.dir}. Any
 * mode but {@code off} stops the server at startup unless {@code memory.server.testing.enabled} is
 * {@code true}, so a deployment cannot be put on recorded answers by one stray property. The mode
 * wraps whatever {@link LocalModels} bean the context holds, the server's own or a test's, so every
 * local chat stage obeys one switch; rerankers are untouched.
 *
 * <p>{@code /api/v1/config} reports {@code testing}, {@code chatReplay}, {@code chatReplayDir}, the
 * fixture files opened ({@code chatReplayFixtures}) and the counts {@code chatReplayServed}, {@code
 * chatReplayRecorded} and {@code chatReplayMisses}, summed over the chat models opened through it.
 */
@Configuration(proxyBeanMethods = false)
public class ChatReplayWiring {

  /**
   * The settings and every chat model opened under them; a post-processor, so it wraps the {@link
   * LocalModels} bean before any stage asks it for a model.
   *
   * @param environment where the three properties are read
   * @return the wiring, also read by {@code /api/v1/config}
   */
  @Bean
  static Settings chatReplaySettings(Environment environment) {
    return Settings.of(
        environment.getProperty("memory.server.testing.enabled", Boolean.class, false),
        environment.getProperty("memory.server.testing.chat-replay.mode", "off"),
        environment.getProperty("memory.server.testing.chat-replay.dir", ""));
  }

  /**
   * The three properties, validated: replay or record needs the test-only switch and a directory.
   */
  public static final class Settings
      implements BeanPostProcessor, org.springframework.core.Ordered {
    @Override
    public int getOrder() {
      return 0;
    }

    private final boolean testing;
    private final ChatReplay.Mode mode;
    private final String dir;
    private final List<ChatModel> opened = new CopyOnWriteArrayList<>();

    private Settings(boolean testing, ChatReplay.Mode mode, String dir) {
      this.testing = testing;
      this.mode = mode;
      this.dir = dir;
    }

    static Settings of(boolean testing, String mode, String dir) {
      var parsed = ChatReplay.Mode.parse(mode);
      var directory = dir == null ? "" : dir.strip();
      if (parsed != ChatReplay.Mode.OFF && !testing) {
        throw new IllegalStateException(
            "memory.server.testing.chat-replay.mode="
                + parsed.name().toLowerCase(java.util.Locale.ROOT)
                + " is test infrastructure (recorded model answers in place of a model); it is"
                + " refused unless memory.server.testing.enabled=true");
      }
      if (parsed != ChatReplay.Mode.OFF && directory.isEmpty()) {
        throw new IllegalStateException(
            "memory.server.testing.chat-replay.mode="
                + parsed.name().toLowerCase(java.util.Locale.ROOT)
                + " needs memory.server.testing.chat-replay.dir, the fixture directory");
      }
      if (parsed != ChatReplay.Mode.OFF) {
        System.out.println(
            "[memory-server] TESTING: chat replay "
                + parsed.name().toLowerCase(java.util.Locale.ROOT)
                + " over "
                + directory
                + "; local chat stages answer from recorded fixtures, not a model");
      }
      return new Settings(testing, parsed, directory);
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
      if (mode == ChatReplay.Mode.OFF || !(bean instanceof LocalModels models)) {
        return bean;
      }
      return new LocalModels() {
        @Override
        public ChatModel chat(String configured, int maxContextLength) {
          var model =
              ChatReplay.open(
                  mode, Path.of(dir), configured, c -> models.chat(c, maxContextLength));
          opened.add(model);
          return model;
        }

        @Override
        public Reranker reranker(String configured) {
          return models.reranker(configured);
        }
      };
    }

    /** The {@code /api/v1/config} keys. */
    public Map<String, String> describe() {
      int served = 0;
      int recorded = 0;
      int misses = 0;
      var fixtures = new java.util.TreeSet<String>();
      for (var model : opened) {
        if (model instanceof ChatReplay.Counted counted) {
          fixtures.add(String.valueOf(counted.fixture().getFileName()));
          served += counted.served();
          recorded += counted.recorded();
          misses += counted.misses();
        }
      }
      var out = new LinkedHashMap<String, String>();
      out.put("testing", String.valueOf(testing));
      out.put("chatReplay", mode.name().toLowerCase(java.util.Locale.ROOT));
      out.put("chatReplayDir", dir);
      out.put("chatReplayFixtures", String.join(",", fixtures));
      out.put("chatReplayServed", String.valueOf(served));
      out.put("chatReplayRecorded", String.valueOf(recorded));
      out.put("chatReplayMisses", String.valueOf(misses));
      return out;
    }
  }
}
