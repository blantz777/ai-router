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
package net.blantz.airouter.registry;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.blantz.airouter.registry.MediaTurns.Kind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@DisplayName("MediaTurns")
@Timeout(20)
class MediaTurnsTest {

  private static final Duration LONG = Duration.ofSeconds(15);
  private static final Duration SHORT = Duration.ofMillis(60);

  private final MediaTurns turns = new MediaTurns(true);
  private final List<String> said = new ArrayList<>();

  private MediaTurns listening() {
    turns.register(Kind.SONG, () -> said.add("music unloads"));
    turns.register(Kind.PICTURE, () -> said.add("art unloads"));
    return turns;
  }

  /** Begins work of a kind on another thread; the latch opens once it has its turn. */
  private CountDownLatch later(final Kind kind) {
    final CountDownLatch begun = new CountDownLatch(1);
    final Thread thread =
        new Thread(
            () -> {
              try {
                if (turns.begin(kind, LONG)) begun.countDown();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    thread.setDaemon(true);
    thread.start();
    return begun;
  }

  private static boolean soon(final CountDownLatch latch) throws InterruptedException {
    return latch.await(5, TimeUnit.SECONDS);
  }

  private static boolean notYet(final CountDownLatch latch) throws InterruptedException {
    return !latch.await(150, TimeUnit.MILLISECONDS);
  }

  @Test
  @DisplayName("the first song has the art server give its memory back; the next one doesn't")
  void firstOfAKindUnloadsTheOther() throws Exception {
    listening();
    assertTrue(turns.begin(Kind.SONG, LONG));
    assertTrue(turns.begin(Kind.SONG, LONG));
    assertEquals(List.of("art unloads"), said);
  }

  @Test
  @DisplayName("the first picture has the music server give its memory back")
  void pictureUnloadsMusic() throws Exception {
    listening();
    assertTrue(turns.begin(Kind.PICTURE, LONG));
    assertEquals(List.of("music unloads"), said);
  }

  @Test
  @DisplayName("a kind that comes back after the other asks for the memory again")
  void unloadsAgainAfterTheOtherKind() throws Exception {
    listening();
    turns.begin(Kind.SONG, LONG);
    turns.end(Kind.SONG);
    turns.begin(Kind.PICTURE, LONG);
    turns.end(Kind.PICTURE);
    turns.begin(Kind.SONG, LONG);
    assertEquals(List.of("art unloads", "music unloads", "art unloads"), said);
  }

  @Test
  @DisplayName("begins without a server to ask")
  void nothingRegistered() throws Exception {
    assertTrue(turns.begin(Kind.SONG, LONG));
  }

  @Test
  @DisplayName("a picture waits for the song in flight, and begins when it ends")
  void pictureWaitsForTheSong() throws Exception {
    listening();
    turns.begin(Kind.SONG, LONG);
    final CountDownLatch picture = later(Kind.PICTURE);
    assertTrue(notYet(picture));
    assertEquals(List.of("art unloads"), said);
    turns.end(Kind.SONG);
    assertTrue(soon(picture));
    assertEquals(List.of("art unloads", "music unloads"), said);
  }

  @Test
  @DisplayName("a picture waits until every song in flight has ended")
  void waitsForAllOfTheOtherKind() throws Exception {
    turns.begin(Kind.SONG, LONG);
    turns.begin(Kind.SONG, LONG);
    final CountDownLatch picture = later(Kind.PICTURE);
    turns.end(Kind.SONG);
    assertTrue(notYet(picture));
    turns.end(Kind.SONG);
    assertTrue(soon(picture));
  }

  @Test
  @DisplayName("false when the other kind's work isn't done in time, and nothing began")
  void givesUp() throws Exception {
    listening();
    turns.begin(Kind.SONG, LONG);
    assertFalse(turns.begin(Kind.PICTURE, SHORT));
    assertEquals(List.of("art unloads"), said);
    turns.end(Kind.SONG);
    // The picture that gave up holds nothing: a song begins at once, and so does a picture after.
    assertTrue(turns.begin(Kind.SONG, SHORT));
    turns.end(Kind.SONG);
    assertTrue(turns.begin(Kind.PICTURE, SHORT));
  }

  @Test
  @DisplayName("a waiting picture goes before a song that arrives after it")
  void theWaitingKindIsOwedTheNextTurn() throws Exception {
    turns.begin(Kind.SONG, LONG);
    final CountDownLatch picture = later(Kind.PICTURE);
    assertTrue(notYet(picture));
    final CountDownLatch song = later(Kind.SONG);
    assertTrue(notYet(song));
    turns.end(Kind.SONG);
    assertTrue(soon(picture));
    assertTrue(notYet(song));
    turns.end(Kind.PICTURE);
    assertTrue(soon(song));
  }

  @Test
  @DisplayName("a second waiting picture begins with the first")
  void waitersOfAKindBeginTogether() throws Exception {
    turns.begin(Kind.SONG, LONG);
    final CountDownLatch one = later(Kind.PICTURE);
    final CountDownLatch two = later(Kind.PICTURE);
    assertTrue(notYet(one));
    turns.end(Kind.SONG);
    assertTrue(soon(one));
    assertTrue(soon(two));
  }

  @Test
  @DisplayName("a picture that gave up while another still waits leaves that one owed the turn")
  void owedWhileOneStillWaits() throws Exception {
    turns.begin(Kind.SONG, LONG);
    final CountDownLatch picture = later(Kind.PICTURE);
    assertTrue(notYet(picture));
    assertFalse(turns.begin(Kind.PICTURE, SHORT));
    final CountDownLatch song = later(Kind.SONG);
    assertTrue(notYet(song));
    turns.end(Kind.SONG);
    assertTrue(soon(picture));
  }

  @Test
  @DisplayName("a song that gave up behind a waiting picture leaves the picture owed the turn")
  void givingUpBehindTheOtherKind() throws Exception {
    turns.begin(Kind.SONG, LONG);
    final CountDownLatch picture = later(Kind.PICTURE);
    assertTrue(notYet(picture));
    assertFalse(turns.begin(Kind.SONG, SHORT));
    assertFalse(turns.begin(Kind.SONG, SHORT));
    turns.end(Kind.SONG);
    assertTrue(soon(picture));
  }

  @Test
  @DisplayName("a picture interrupted while it waits holds nothing afterwards")
  void interruptedWhileWaiting() throws Exception {
    turns.begin(Kind.SONG, LONG);
    final CountDownLatch thrown = new CountDownLatch(1);
    final Thread picture =
        new Thread(
            () -> {
              try {
                turns.begin(Kind.PICTURE, LONG);
              } catch (InterruptedException e) {
                thrown.countDown();
              }
            });
    picture.setDaemon(true);
    picture.start();
    // Once a second song is refused, the picture is waiting and owed the turn.
    while (turns.begin(Kind.SONG, SHORT)) {
      turns.end(Kind.SONG);
    }
    picture.interrupt();
    assertTrue(soon(thrown));
    assertTrue(turns.begin(Kind.SONG, SHORT));
  }

  @Test
  @DisplayName("an ended song counts once: a second end doesn't let a picture in beside a song")
  void endCountsDown() throws Exception {
    turns.begin(Kind.SONG, LONG);
    turns.begin(Kind.SONG, LONG);
    turns.end(Kind.SONG);
    assertFalse(turns.begin(Kind.PICTURE, SHORT));
    turns.end(Kind.SONG);
    assertTrue(turns.begin(Kind.PICTURE, SHORT));
  }

  @Test
  @DisplayName("off: songs and pictures begin together and nothing is asked to unload")
  void off() throws Exception {
    final MediaTurns none = new MediaTurns(false);
    none.register(Kind.PICTURE, () -> said.add("art unloads"));
    assertTrue(none.begin(Kind.SONG, SHORT));
    assertTrue(none.begin(Kind.PICTURE, SHORT));
    none.end(Kind.SONG);
    none.end(Kind.PICTURE);
    assertTrue(said.isEmpty());
  }
}
