package com.lantz.airouter.config;

import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * The dashboard's service cards and health probes ({@code dashboard.*} in {@code
 * dashboard.properties}), so hosts come from {@code cluster.properties} rather than from code.
 */
@Configuration
@ConfigurationProperties(prefix = "dashboard")
@Getter
@Setter
public class DashboardProperties {

  /** Creates the container; Spring binds {@code dashboard.*} into it. */
  public DashboardProperties() {}

  /** Cards in display order. */
  private List<Service> services = new ArrayList<>();

  /** Ingest watcher's feed status endpoint, proxied for the feed table. */
  private String ingestStatusUrl = "";

  /** One dashboard card and the URL probed for its health. */
  @Getter
  @Setter
  public static class Service {

    /** Creates an empty card; Spring binds {@code dashboard.services[N].*} into it. */
    public Service() {}

    private String key = "";
    private String name = "";
    private String desc = "";
    private String probe = "";
    private String link = "";
    private String dashboard = "";

    /**
     * The service's HTTPS address through the NAS's reverse proxy ({@code public-url}), shown on
     * its card beside the LAN link; blank for services without one.
     */
    private String publicUrl = "";

    /**
     * The service's {@code /actuator/info} URL, for the commit and build time shown on its card
     * ({@code /api/versions}); blank for services we don't build.
     */
    private String info = "";

    /**
     * The node id of the Ollama gate shown on this card ({@code GET /api/gates}); blank for cards
     * that aren't Ollama nodes.
     */
    private String gate = "";

    /**
     * The page's section this card is drawn in: {@code apps} for an app people use, blank for the
     * cluster's own parts.
     */
    private String section = "";

    /**
     * The URL shown on the card: {@code link} when set, else the probe URL.
     *
     * @return the card's link
     */
    public String getLink() {
      return link == null || link.isBlank() ? probe : link;
    }
  }
}
