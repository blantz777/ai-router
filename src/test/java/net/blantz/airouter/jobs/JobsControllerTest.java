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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

@DisplayName("JobsController")
class JobsControllerTest {

  private final BriefingJob job = mock(BriefingJob.class);
  private final JobScheduler scheduler = mock(JobScheduler.class);
  private final JobsController controller = new JobsController(job, scheduler);
  private final JobScheduler.Run run =
      new JobScheduler.Run("a", Instant.EPOCH, 1, "OK", "no", "RESULT: no", false);

  private static MockHttpServletRequest from(final String address) {
    final MockHttpServletRequest r = new MockHttpServletRequest();
    r.setRemoteAddr(address);
    return r;
  }

  @Test
  @DisplayName("lists the jobs and the file's problems")
  void jobs() {
    final JobScheduler.Status s =
        new JobScheduler.Status("a", "prompt", "0 0 9 * * *", "UTC", true, null, null, run);
    when(scheduler.status()).thenReturn(List.of(s));
    when(scheduler.errors()).thenReturn(List.of("b: bad"));
    final Map<String, Object> out = controller.jobs();
    assertEquals(List.of(s), out.get("jobs"));
    assertEquals(List.of("b: bad"), out.get("errors"));
  }

  @Test
  @DisplayName("runs history, clamped")
  void runs() {
    when(scheduler.history("a", 200)).thenReturn(List.of(run));
    when(scheduler.history("a", 1)).thenReturn(List.of());
    assertEquals(List.of(run), controller.runs("a", 999));
    assertEquals(List.of(), controller.runs("a", 0));
  }

  @Test
  @DisplayName("run now and reload: this host only; unknown job 404")
  void runAndReload() {
    when(scheduler.run("a", "run now")).thenReturn(Optional.of(run));
    when(scheduler.run("x", "run now")).thenReturn(Optional.empty());
    when(scheduler.reload()).thenReturn(List.of());
    assertEquals(run, controller.runJob("a", from("127.0.0.1")).getBody());
    assertEquals(404, controller.runJob("x", from("127.0.0.1")).getStatusCode().value());
    assertEquals(403, controller.runJob("a", from("10.255.255.254")).getStatusCode().value());
    assertEquals(List.of(), controller.reload(from("127.0.0.1")).getBody().get("errors"));
    assertEquals(403, controller.reload(from("10.255.255.254")).getStatusCode().value());
  }

  @Test
  @DisplayName("the briefing runs only for this host")
  void briefingRun() {
    final BriefingJob.Run r =
        new BriefingJob.Run(Instant.EPOCH, Instant.EPOCH, 0, 0, 0, "", "NOT_ASKED", "", 0);
    when(job.run(false)).thenReturn(r);
    assertEquals(r, controller.run(false, from("127.0.0.1")).getBody());
    assertEquals(403, controller.run(true, from("10.255.255.254")).getStatusCode().value());
    verify(job, never()).run(true);
  }

  @Test
  @DisplayName("latest is the newest briefing's HTML, or 404")
  void latest() throws Exception {
    when(job.latest()).thenReturn(Optional.empty(), Optional.of("<p>b</p>"));
    assertEquals(404, controller.latest().getStatusCode().value());
    assertEquals("<p>b</p>", controller.latest().getBody());
  }
}
