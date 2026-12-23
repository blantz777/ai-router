/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.jobs;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import java.io.InputStream;
import java.util.Properties;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.rag.RagModels;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * Builds a real briefing from the live cluster (Qdrant on the NAS, the fast model on defiant,
 * SearXNG on mini3) into {@code BRIEFING_LIVE_DIR}. Off unless that variable is set; mails it only
 * with {@code BRIEFING_LIVE_SEND=1} (with the settings in ~/ai-env/router/smtp.properties).
 *
 * <pre>BRIEFING_LIVE_DIR=/tmp/briefing ./gradlew :ai-router:test --tests '*BriefingLiveTest'</pre>
 */
@EnabledIfEnvironmentVariable(named = "BRIEFING_LIVE_DIR", matches = ".+")
class BriefingLiveTest {

  @Test
  void liveBriefing() throws Exception {
    final Properties p = new Properties();
    for (final String f : new String[] {"jobs.properties", "rag.properties"}) {
      try (InputStream in = getClass().getClassLoader().getResourceAsStream(f)) {
        p.load(in);
      }
    }
    p.setProperty("cluster.briefing.out-dir", System.getenv("BRIEFING_LIVE_DIR"));
    p.setProperty(
        "cluster.briefing.mail-settings",
        System.getProperty("user.home") + "/ai-env/router/smtp.properties");
    if (System.getenv("BRIEFING_LIVE_HOURS") != null) {
      p.setProperty(
          "cluster.briefing.first-lookback", "PT" + System.getenv("BRIEFING_LIVE_HOURS") + "H");
    }
    // The binder doesn't resolve ${...}: the values cluster.properties gives on defiant.
    p.setProperty("cluster.briefing.classify-url", "http://localhost:11434");
    p.setProperty("cluster.briefing.classify-model", "gpt-oss:120b");
    p.setProperty("cluster.briefing.classify-num-ctx", "32768");
    final BriefingProperties props =
        new Binder(new MapConfigurationPropertySource(p))
            .bind("cluster.briefing", BriefingProperties.class)
            .get();
    final QdrantClient client =
        new QdrantClient(
            QdrantGrpcClient.newBuilder("10.0.0.254", 6334, false, false)
                .withApiKey(
                    java.nio.file.Files.readString(
                            java.nio.file.Path.of(
                                System.getProperty("user.home"),
                                ".config/ai-secrets/qdrant.api-key"))
                        .strip())
                .build());
    final LocalConfig local = mock(LocalConfig.class);
    when(local.getDefaultModelUrl()).thenReturn("http://localhost:11434");
    when(local.getDefaultModelName()).thenReturn("qwen3.5:4b");
    when(local.getDefaultModelTimeoutMs()).thenReturn(120_000L);
    final BriefingJob job =
        new BriefingJob(
            props,
            new FeedItems(client, p.getProperty("qdrant.collection")),
            RagModels.embeddingModel(),
            new MoreReading("http://10.0.1.248:8888"),
            local,
            16384); // cluster.num-ctx.fast: another value would reload the model
    final BriefingJob.Run run = job.run("1".equals(System.getenv("BRIEFING_LIVE_SEND")));
    System.out.println("BRIEFING-RUN " + run);
    client.close();
  }
}
