package com.lantz.airouter.jobs;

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
  private final BriefingProperties props = new BriefingProperties();
  private final JobsController controller = new JobsController(job, props);

  private static MockHttpServletRequest from(final String address) {
    final MockHttpServletRequest r = new MockHttpServletRequest();
    r.setRemoteAddr(address);
    return r;
  }

  @Test
  @DisplayName("lists the briefing with its last run")
  @SuppressWarnings("unchecked")
  void jobs() {
    props.setTopics(List.of(new BriefingProperties.Topic("Apple", "x")));
    final Map<String, Object> b = (Map<String, Object>) controller.jobs().get("briefing");
    assertEquals(List.of("Apple"), b.get("topics"));
    assertEquals("0 0 8 * * *", b.get("cron"));
  }

  @Test
  @DisplayName("runs only for this host")
  void run() {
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
