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
package com.integrallis.memory.langchain4j;

import com.integrallis.memory.api.model.MemoryMessage;
import dev.langchain4j.data.audio.Audio;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.VideoContent;
import dev.langchain4j.data.pdf.PdfFile;
import dev.langchain4j.data.video.Video;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A user message's parts, kept in the session's data next to {@link ToolCalls} (#349): text, images
 * (with their detail level), audio, video and PDF files, each by URL or base64 data with its mime
 * type, and the message's name. A turn holds only text, so without these a rebuilt message would
 * lose its images. A content type not listed here cannot be rebuilt, and is refused when the
 * message is added rather than dropped silently ({@link #encode}).
 */
final class ContentParts {

  static final String PREFIX = "langchain4j.content:";

  private ContentParts() {}

  static String keyOf(MemoryMessage turn) {
    return PREFIX + turn.createdAt();
  }

  /**
   * The data to keep for a user message that is more than one piece of text, or has a name; empty
   * for plain text, which the turn holds.
   *
   * @throws IllegalArgumentException for a content type that could not be rebuilt
   */
  static Optional<String> encode(UserMessage message) {
    if (message.hasSingleText() && message.name() == null) {
      return Optional.empty();
    }
    var fields = new ArrayList<String>();
    fields.add(message.name() == null ? "" : message.name());
    for (Content content : message.contents()) {
      if (content instanceof TextContent text) {
        fields.add("text");
        fields.add(text.text());
      } else if (content instanceof ImageContent image) {
        fields.add("image");
        addMedia(fields, image.image().url(), image.image().base64Data(), image.image().mimeType());
        fields.add(image.detailLevel() == null ? "" : image.detailLevel().name());
      } else if (content instanceof AudioContent audio) {
        fields.add("audio");
        addMedia(fields, audio.audio().url(), audio.audio().base64Data(), audio.audio().mimeType());
      } else if (content instanceof VideoContent video) {
        fields.add("video");
        addMedia(fields, video.video().url(), video.video().base64Data(), video.video().mimeType());
      } else if (content instanceof PdfFileContent pdf) {
        fields.add("pdf");
        addMedia(fields, pdf.pdfFile().url(), pdf.pdfFile().base64Data(), pdf.pdfFile().mimeType());
      } else {
        throw new IllegalArgumentException(
            "MemoryChatMemory cannot keep "
                + content.getClass().getName()
                + " in working memory and rebuild it later; refusing the message rather than"
                + " dropping that part (#349)");
      }
    }
    return Optional.of(ToolCalls.join(fields));
  }

  private static void addMedia(List<String> fields, URI url, String base64, String mime) {
    fields.add(url == null ? "" : url.toString());
    fields.add(base64 == null ? "" : base64);
    fields.add(mime == null ? "" : mime);
  }

  /** The user message {@code turn} was, when its parts were kept; empty otherwise. */
  static Optional<UserMessage> rebuild(MemoryMessage turn, Map<String, String> data) {
    var kept = data.get(keyOf(turn));
    if (kept == null || turn.role() != MemoryMessage.Role.USER) {
      return Optional.empty();
    }
    var fields = ToolCalls.split(kept);
    var name = fields.isEmpty() || fields.getFirst().isEmpty() ? null : fields.getFirst();
    var contents = new ArrayList<Content>();
    var i = 1;
    while (i < fields.size()) {
      var type = fields.get(i++);
      switch (type) {
        case "text" -> contents.add(TextContent.from(fields.get(i++)));
        case "image" -> {
          var image =
              Image.builder()
                  .url(uri(fields.get(i)))
                  .base64Data(blank(fields.get(i + 1)))
                  .mimeType(blank(fields.get(i + 2)))
                  .build();
          var detail = fields.get(i + 3);
          i += 4;
          contents.add(
              detail.isEmpty()
                  ? ImageContent.from(image)
                  : ImageContent.from(image, ImageContent.DetailLevel.valueOf(detail)));
        }
        case "audio" -> {
          contents.add(
              AudioContent.from(
                  Audio.builder()
                      .url(uri(fields.get(i)))
                      .base64Data(blank(fields.get(i + 1)))
                      .mimeType(blank(fields.get(i + 2)))
                      .build()));
          i += 3;
        }
        case "video" -> {
          contents.add(
              VideoContent.from(
                  Video.builder()
                      .url(uri(fields.get(i)))
                      .base64Data(blank(fields.get(i + 1)))
                      .mimeType(blank(fields.get(i + 2)))
                      .build()));
          i += 3;
        }
        case "pdf" -> {
          contents.add(
              PdfFileContent.from(
                  PdfFile.builder()
                      .url(uri(fields.get(i)))
                      .base64Data(blank(fields.get(i + 1)))
                      .mimeType(blank(fields.get(i + 2)))
                      .build()));
          i += 3;
        }
        default -> {
          return Optional.empty();
        }
      }
    }
    return Optional.of(
        name == null ? UserMessage.from(contents) : UserMessage.from(name, contents));
  }

  private static URI uri(String value) {
    return value.isEmpty() ? null : URI.create(value);
  }

  private static String blank(String value) {
    return value.isEmpty() ? null : value;
  }
}
