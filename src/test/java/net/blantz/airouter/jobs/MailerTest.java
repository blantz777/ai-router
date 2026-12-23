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
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;

@DisplayName("Mailer")
class MailerTest {

  /** A mail server that keeps what it is given instead of sending it, or refuses it. */
  private static final class Outbox extends JavaMailSenderImpl {
    private final List<MimeMessage> sent = new ArrayList<>();
    private boolean refuses;

    @Override
    public void send(final MimeMessage... messages) {
      if (refuses) throw new MailSendException("refused");
      sent.addAll(List.of(messages));
    }

    private MimeMessage only() {
      assertEquals(1, sent.size());
      return sent.get(0);
    }
  }

  @TempDir Path dir;

  private final Outbox outbox = new Outbox();

  private Mailer mailer(final Path settings, final JavaMailSenderImpl sender) {
    return new Mailer(settings) {
      @Override
      JavaMailSenderImpl sender() {
        return sender;
      }
    };
  }

  private Path settings(final String text) throws Exception {
    return Files.writeString(dir.resolve("smtp.properties"), text);
  }

  @Test
  @DisplayName("without a settings file nothing is sent; an unreadable one is a failure")
  void notConfigured() throws Exception {
    assertEquals(
        Mailer.Outcome.NOT_CONFIGURED,
        new Mailer(dir.resolve("none")).send("s", "t", "h").outcome());
    final Path d = Files.createDirectories(dir.resolve("adir"));
    assertEquals(Mailer.Outcome.NOT_CONFIGURED, new Mailer(d).send("s", "t", "h").outcome());
    final Path unreadable = Files.writeString(dir.resolve("locked"), "host=x");
    assertTrue(unreadable.toFile().setReadable(false));
    try {
      assertEquals(Mailer.Outcome.FAILED, new Mailer(unreadable).send("s", "t", "h").outcome());
    } finally {
      unreadable.toFile().setReadable(true);
    }
  }

  @ParameterizedTest(name = "case {index}")
  @ValueSource(
      strings = {"host=smtp.x\nusername=u\n", "username=u@x\npassword=p\n", "host=h\npassword=p\n"})
  @DisplayName("settings missing the password, the host or the username send nothing")
  void anAccountMissingAPartIsNotConfigured(final String text) throws Exception {
    assertEquals(
        Mailer.Outcome.NOT_CONFIGURED,
        mailer(settings(text), outbox).send("s", "t", "h").outcome());
    assertEquals(List.of(), outbox.sent);
  }

  @Test
  @DisplayName("sends HTML with a text part over STARTTLS, from and to the account by default")
  void sends() throws Exception {
    final Path f = settings("host=smtp.mail.me.com\nusername=me@icloud.com\npassword=secret\n");
    final Mailer.Result r = mailer(f, outbox).send("Subject", "text", "<p>html</p>");
    assertEquals(Mailer.Outcome.SENT, r.outcome());
    final MimeMessage m = outbox.only();
    assertEquals("Subject", m.getSubject());
    assertEquals("me@icloud.com", m.getAllRecipients()[0].toString());
    assertEquals(587, outbox.getPort());
    assertEquals("true", outbox.getJavaMailProperties().getProperty("mail.smtp.starttls.enable"));
  }

  @Test
  @DisplayName("the server is given the account; the message has its sender and both bodies")
  void theServerGetsTheAccountAndTheMessageItsSenderAndBothBodies() throws Exception {
    // With both a password and a password file, the password in the settings is the one used.
    final Path f =
        settings(
            "host=smtp.x\nusername=u@x\npassword=inline\npassword-file="
                + Files.writeString(dir.resolve("pw"), "fromfile")
                + "\nfrom=c@d\n");
    assertEquals(
        Mailer.Outcome.SENT, mailer(f, outbox).send("S", "plain body", "<p>h</p>").outcome());
    assertEquals("smtp.x", outbox.getHost());
    assertEquals("u@x", outbox.getUsername());
    assertEquals("inline", outbox.getPassword());
    assertEquals("UTF-8", outbox.getDefaultEncoding());
    final MimeMessage m = outbox.only();
    assertEquals("c@d", m.getFrom()[0].toString());
    m.saveChanges();
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    m.writeTo(out);
    final String raw = out.toString(StandardCharsets.UTF_8);
    assertTrue(raw.contains("plain body"));
    assertTrue(raw.contains("<p>h</p>"));
  }

  @Test
  @DisplayName("a refusal, a bad address or a bad port is a failure without the password")
  void failures() throws Exception {
    final Path f =
        settings(
            "host=h\nusername=u@x\npassword=secret\nport=465\nstarttls=false\nto=a@b\nfrom=c@d\n");
    outbox.refuses = true;
    final Mailer.Result r = mailer(f, outbox).send("s", "t", "h");
    assertEquals(Mailer.Outcome.FAILED, r.outcome());
    assertTrue(r.detail().contains("refused") && !r.detail().contains("secret"));
    assertEquals("false", outbox.getJavaMailProperties().getProperty("mail.smtp.starttls.enable"));

    Files.writeString(f, "host=h\nusername=u@x\npassword=p\nto=not an address<\n");
    assertEquals(
        Mailer.Outcome.FAILED, mailer(f, new JavaMailSenderImpl()).send("s", "t", "h").outcome());
    Files.writeString(f, "host=h\nusername=u\npassword=p\nport=x\n");
    assertEquals(Mailer.Outcome.FAILED, new Mailer(f).send("s", "t", "h").outcome());
    assertTrue(new Mailer(f).sender() != null);
  }

  @Test
  @DisplayName("the password can come from a file of its own; a missing or unreadable one fails")
  void passwordFile() throws Exception {
    final Path token = Files.writeString(dir.resolve("token"), "secret\n");
    final Path f = settings("host=h\nusername=u@x\npassword-file=" + token + "\n");
    assertEquals(Mailer.Outcome.SENT, mailer(f, outbox).send("s", "t", "h").outcome());
    assertEquals("secret", outbox.getPassword());

    Files.writeString(f, "host=h\nusername=u@x\npassword-file=~/no-such-token-file\n");
    assertEquals(Mailer.Outcome.NOT_CONFIGURED, new Mailer(f).send("s", "t", "h").outcome());
    assertTrue(token.toFile().setReadable(false));
    try {
      Files.writeString(f, "host=h\nusername=u@x\npassword-file=" + token + "\n");
      assertEquals(Mailer.Outcome.FAILED, new Mailer(f).send("s", "t", "h").outcome());
    } finally {
      token.toFile().setReadable(true);
    }
  }

  @Test
  @DisplayName("a password file under ~/ is read from the home folder")
  void aPasswordFileUnderTildeIsReadFromTheHomeFolder() throws Exception {
    Files.writeString(dir.resolve("pw"), "secret-from-home\n");
    final Path f = settings("host=h\nusername=u@x\npassword-file=~/pw\n");
    final String home = System.getProperty("user.home");
    System.setProperty("user.home", dir.toString());
    try {
      assertEquals(Mailer.Outcome.SENT, mailer(f, outbox).send("s", "t", "h").outcome());
      assertEquals("secret-from-home", outbox.getPassword());
    } finally {
      System.setProperty("user.home", home);
    }
  }
}
