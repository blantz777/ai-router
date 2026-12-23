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

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.config.ThisHost;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /api/jobs}: the scheduled jobs of {@code jobs.yaml} (cluster-build#9), and the briefing's
 * own endpoints (cluster-build#11). Running and reloading answer only the router's own host: a job
 * can send email and comment on issues.
 */
@RestController
@RequestMapping("/api/jobs")
public class JobsController {

  private final BriefingJob briefing;
  private final JobScheduler scheduler;

  /**
   * Creates the controller.
   *
   * @param briefing the briefing job
   * @param scheduler the job scheduler
   */
  public JobsController(final BriefingJob briefing, final JobScheduler scheduler) {
    this.briefing = briefing;
    this.scheduler = scheduler;
  }

  /**
   * The jobs, their next and last runs, and any problems in the file.
   *
   * @return {@code {"jobs": [...], "errors": [...]}}
   */
  @GetMapping
  public Map<String, Object> jobs() {
    final Map<String, Object> out = new LinkedHashMap<>();
    out.put("jobs", scheduler.status());
    out.put("errors", scheduler.errors());
    return out;
  }

  /**
   * One job's runs, newest first.
   *
   * @param name the job
   * @param limit at most this many (default 20)
   * @return the runs
   */
  @GetMapping("/{name}/runs")
  public List<JobScheduler.Run> runs(
      @PathVariable final String name, @RequestParam(defaultValue = "20") final int limit) {
    return scheduler.history(name, Math.max(1, Math.min(limit, 200)));
  }

  /**
   * Runs a job now.
   *
   * @param name the job
   * @param request the HTTP request (its caller's address)
   * @return the run, 404 for no such job, 403 from another host
   */
  @PostMapping("/{name}/run")
  public ResponseEntity<JobScheduler.Run> runJob(
      @PathVariable final String name, final HttpServletRequest request) {
    if (!ThisHost.is(request.getRemoteAddr())) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    return scheduler
        .run(name, "run now")
        .map(ResponseEntity::ok)
        .orElse(ResponseEntity.notFound().build());
  }

  /**
   * Reads {@code jobs.yaml} again.
   *
   * @param request the HTTP request
   * @return the problems found, or 403
   */
  @PostMapping("/reload")
  public ResponseEntity<Map<String, Object>> reload(final HttpServletRequest request) {
    if (!ThisHost.is(request.getRemoteAddr())) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    final List<String> errors = scheduler.reload();
    return ResponseEntity.ok(Map.of("jobs", scheduler.status().size(), "errors", errors));
  }

  /**
   * Builds the briefing now, outside its schedule.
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
