package com.lantz.airouter.jobs;

import com.lantz.airouter.config.ThisHost;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /api/jobs}: the scheduled jobs (cluster-build#9's start; one so far, the briefing of
 * cluster-build#11).
 */
@RestController
@RequestMapping("/api/jobs")
public class JobsController {

  private final BriefingJob briefing;
  private final BriefingProperties props;

  /**
   * Creates the controller.
   *
   * @param briefing the briefing job
   * @param props its settings
   */
  public JobsController(final BriefingJob briefing, final BriefingProperties props) {
    this.briefing = briefing;
    this.props = props;
  }

  /**
   * The jobs and their last runs.
   *
   * @return {@code {"briefing": {enabled, cron, topics, lastRun}}}
   */
  @GetMapping
  public Map<String, Object> jobs() {
    final Map<String, Object> b = new LinkedHashMap<>();
    b.put("enabled", props.isEnabled());
    b.put("cron", props.getCron());
    b.put("topics", props.getTopics().stream().map(BriefingProperties.Topic::getName).toList());
    b.put("lastRun", briefing.last());
    return Map.of("briefing", b);
  }

  /**
   * Builds the briefing now; only from the router's own host, since it can send email.
   *
   * @param send whether to mail it ({@code false}: only saved, the "since" mark stays)
   * @param request the HTTP request (its caller's address)
   * @return the run, or 403
   */
  @PostMapping("/briefing/run")
  public ResponseEntity<BriefingJob.Run> run(
      @RequestParam(defaultValue = "false") final boolean send, final HttpServletRequest request) {
    if (!ThisHost.is(request.getRemoteAddr())) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    return ResponseEntity.ok(briefing.run(send));
  }

  /**
   * The newest briefing, as its email's HTML.
   *
   * @return the page, or 404 before the first
   * @throws IOException if it can't be read
   */
  @GetMapping("/briefing/latest")
  public ResponseEntity<String> latest() throws IOException {
    return briefing
        .latest()
        .map(html -> ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(html))
        .orElse(ResponseEntity.notFound().build());
  }
}
