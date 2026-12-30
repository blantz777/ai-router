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
package net.blantz.airouter.music;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.util.Map;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.registry.MediaTurns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.ResponseEntity;

@DisplayName("MusicController")
class MusicControllerTest {

  private static final byte[] MP3 = {'I', 'D', '3', 1, 2, 3};
  private static final String BODY = "{\"prompt\":\" country \",\"lyrics\":\" [Verse 1]\\nHello \"";

  private final ObjectMapper mapper = new ObjectMapper();
  private final MusicProperties props = new MusicProperties();
  private final MusicServer server = mock(MusicServer.class);
  private final MusicSwap swap = mock(MusicSwap.class);
  private final MediaTurns turns = mock(MediaTurns.class);
  private final MusicController controller = new MusicController(props, server, swap, turns);

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  @AfterEach
  void tearDown() throws Exception {
    Metrics.removeRegistry(meters);
  }

  private double counted(final String result) {
    return meters.counter("airouter.music", "result", result).count();
  }

  @BeforeEach
  void setUp() throws Exception {
    Metrics.addRegistry(meters);
    props.setUrl("http://music");
    when(turns.begin(any(), any())).thenReturn(true);
    when(server.awaitReady()).thenReturn(true);
    when(server.compose(any())).thenReturn(MP3);
  }

  private ResponseEntity<?> make(final String json) throws IOException {
    return controller.music(mapper.readTree(json));
  }

  private Song sent() throws Exception {
    final ArgumentCaptor<Song> song = ArgumentCaptor.forClass(Song.class);
    verify(server).compose(song.capture());
    return song.getValue();
  }

  private static void assertError(
      final int status, final String message, final ResponseEntity<?> res) {
    assertEquals(status, res.getStatusCode().value());
    assertEquals(Map.of("error", message), res.getBody());
  }

  @Test
  @DisplayName("makes the song between begin and end, and answers its audio")
  void makesASong() throws Exception {
    final ResponseEntity<?> res = make(BODY + ",\"duration\":45,\"bpm\":96,\"format\":\" WAV \"}");

    assertEquals(200, res.getStatusCode().value());
    assertEquals("audio/wav", res.getHeaders().getContentType().toString());
    assertArrayEquals(MP3, (byte[]) res.getBody());
    assertEquals(new Song("country", "[Verse 1]\nHello", 45, 96, "wav"), sent());
    final InOrder order = inOrder(swap, server);
    order.verify(swap).begin();
    order.verify(server).awaitReady();
    order.verify(server).compose(any());
    order.verify(swap).end();
    assertEquals(1.0, counted("ok"));
  }

  @Test
  @DisplayName("the song's log line says how many milliseconds it took, not a clock reading")
  void theSongIsLoggedWithTheTimeItTook() throws Exception {
    try (LogCapture log = new LogCapture(MusicController.class)) {
      make(BODY + "}");
      final String line =
          log.lines().stream().filter(l -> l.contains("chars of lyrics")).findFirst().orElseThrow();
      final java.util.regex.Matcher m =
          java.util.regex.Pattern.compile(", (\\d+) ms, 6 bytes").matcher(line);
      assertTrue(m.find(), line);
      assertTrue(Long.parseLong(m.group(1)) < 10_000, line);
    }
  }

  @Test
  @DisplayName("defaults: the configured format and length, no tempo")
  void defaults() throws Exception {
    final ResponseEntity<?> res = make(BODY + "}");

    assertEquals("audio/mpeg", res.getHeaders().getContentType().toString());
    assertEquals(new Song("country", "[Verse 1]\nHello", 60, null, "mp3"), sent());
  }

  @Test
  @DisplayName("flac is answered as audio/flac")
  void flac() throws Exception {
    assertEquals(
        "audio/flac",
        make(BODY + ",\"format\":\"flac\"}").getHeaders().getContentType().toString());
  }

  @Test
  @DisplayName("the length is kept between ten seconds and the maximum")
  void clampsLength() throws Exception {
    make(BODY + ",\"duration\":3}");
    assertEquals(10, sent().seconds());
    clearInvocations(server);
    make(BODY + ",\"duration\":10}");
    assertEquals(10, sent().seconds());
    clearInvocations(server);
    make(BODY + ",\"duration\":9000}");
    assertEquals(300, sent().seconds());
  }

  @Test
  @DisplayName("a tempo outside 30 to 300 is left to the model")
  void tempoRange() throws Exception {
    make(BODY + ",\"bpm\":29}");
    assertNull(sent().bpm());
    clearInvocations(server);
    make(BODY + ",\"bpm\":30}");
    assertEquals(30, sent().bpm());
    clearInvocations(server);
    make(BODY + ",\"bpm\":300}");
    assertEquals(300, sent().bpm());
    clearInvocations(server);
    make(BODY + ",\"bpm\":301}");
    assertNull(sent().bpm());
  }

  @Test
  @DisplayName("400 without a prompt or lyrics, or with too much of either, or an unknown format")
  void badRequests() throws Exception {
    props.setMaxPromptChars(7);
    props.setMaxLyricsChars(15);
    assertEquals(200, make(BODY + "}").getStatusCode().value());
    assertError(400, "prompt is required", make("{\"lyrics\":\"la\"}"));
    assertError(400, "lyrics is required", make("{\"prompt\":\"pop\",\"lyrics\":\"  \"}"));
    assertError(
        400,
        "prompt is longer than 7 characters",
        make("{\"prompt\":\"country!\",\"lyrics\":\"la\"}"));
    assertError(
        400,
        "lyrics is longer than 15 characters",
        make("{\"prompt\":\"pop\",\"lyrics\":\"[Verse 1]\\nHello!\"}"));
    assertError(400, "format is mp3, wav or flac", make(BODY + ",\"format\":\"ogg\"}"));
    verify(swap, times(1)).begin();
  }

  @Test
  @DisplayName("503 when music is off, without touching the swap")
  void off() throws Exception {
    props.setUrl(" ");
    assertError(503, "music is off", make(BODY + "}"));
    verifyNoInteractions(swap, server);
  }

  @Test
  @DisplayName("503 when the server isn't ready, fails, is unreachable or the wait is interrupted")
  void failures() throws Exception {
    when(server.awaitReady()).thenReturn(false);
    assertError(503, "music failed", make(BODY + "}"));
    verify(server, never()).compose(any());

    when(server.awaitReady()).thenReturn(true);
    when(server.compose(any())).thenThrow(new MusicException("failed"));
    assertError(503, "music failed", make(BODY + "}"));

    reset(server);
    when(server.awaitReady()).thenReturn(true);
    when(server.compose(any())).thenThrow(new IOException("refused"));
    assertError(503, "music failed", make(BODY + "}"));

    reset(server);
    when(server.awaitReady()).thenThrow(new InterruptedException());
    assertError(503, "music failed", make(BODY + "}"));
    assertTrue(Thread.interrupted());

    verify(swap, times(4)).begin();
    verify(swap, times(4)).end();
    assertEquals(2.0, counted("unreachable"));
    assertEquals(1.0, counted("failed"));
    assertEquals(1.0, counted("interrupted"));
    assertEquals(0.0, counted("ok"));
  }

  @Test
  @DisplayName("takes its turn before making room, and gives it back when done")
  void takesItsTurn() throws Exception {
    make(BODY + "}");
    final org.mockito.InOrder order = inOrder(turns, swap);
    order.verify(turns).begin(MediaTurns.Kind.SONG, props.getTimeout());
    order.verify(swap).begin();
    order.verify(swap).end();
    order.verify(turns).end(MediaTurns.Kind.SONG);
  }

  @Test
  @DisplayName("says how its server gives its memory back")
  void registersItsUnload() {
    verify(turns).register(eq(MediaTurns.Kind.SONG), any());
  }

  @Test
  @DisplayName("503, counted busy, when the machine is still making pictures; no room is made")
  void noTurn() throws Exception {
    when(turns.begin(any(), any())).thenReturn(false);
    assertError(503, "music failed", make(BODY + "}"));
    assertEquals(1.0, counted("busy"));
    verifyNoInteractions(swap);
    verify(turns, never()).end(any());
  }

  @Test
  @DisplayName("503, counted interrupted, when interrupted while waiting for its turn")
  void interruptedWaitingForItsTurn() throws Exception {
    when(turns.begin(any(), any())).thenThrow(new InterruptedException("stop"));
    assertError(503, "music failed", make(BODY + "}"));
    assertTrue(Thread.interrupted());
    assertEquals(1.0, counted("interrupted"));
    verifyNoInteractions(swap);
  }

  @Test
  @DisplayName("gives its turn back when no room could be made")
  void turnGivenBackWithoutRoom() throws Exception {
    org.mockito.Mockito.doThrow(
            new net.blantz.airouter.gate.NodeBusyException(
                "n", "m", 1, java.time.Duration.ofMinutes(10)))
        .when(swap)
        .begin();
    make(BODY + "}");
    verify(turns).end(MediaTurns.Kind.SONG);
  }

  @Test
  @DisplayName("gives its turn back when interrupted while room is made")
  void turnGivenBackWhenInterrupted() throws Exception {
    org.mockito.Mockito.doThrow(new InterruptedException("stop")).when(swap).begin();
    make(BODY + "}");
    assertTrue(Thread.interrupted());
    verify(turns).end(MediaTurns.Kind.SONG);
  }

  @Test
  @DisplayName("503, counted busy, when no room could be made; nothing is sent and nothing ended")
  void noRoom() throws Exception {
    org.mockito.Mockito.doThrow(
            new net.blantz.airouter.gate.NodeBusyException(
                "n", "m", 1, java.time.Duration.ofMinutes(10)))
        .when(swap)
        .begin();
    assertError(
        503, "music failed", make(BODY + ",\"duration\":45,\"bpm\":96,\"format\":\" WAV \"}"));
    assertEquals(1.0, counted("busy"));
    verify(swap, org.mockito.Mockito.never()).end();

    org.mockito.Mockito.doThrow(new InterruptedException("x")).when(swap).begin();
    assertError(
        503, "music failed", make(BODY + ",\"duration\":45,\"bpm\":96,\"format\":\" WAV \"}"));
    assertTrue(Thread.interrupted(), "the interrupt is kept");
    assertEquals(1.0, counted("interrupted"));
    verify(swap, org.mockito.Mockito.never()).end();
  }
}
