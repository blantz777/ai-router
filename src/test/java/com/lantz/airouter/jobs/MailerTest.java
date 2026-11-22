package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import jakarta.mail.internet.MimeMessage;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;

@DisplayName("Mailer")
class MailerTest {

  @TempDir Path dir;

  private Mailer mailer(final Path settings, final JavaMailSenderImpl sender) {
    return new Mailer(settings) {
      @Override
      JavaMailSenderImpl sender() {
        return sender;
      }
    };
  }

  @Test
  @DisplayName("without a settings file, or with one missing the account, nothing is sent")
  void notConfigured() throws Exception {
    assertEquals(
        Mailer.Outcome.NOT_CONFIGURED,
        new Mailer(dir.resolve("none")).send("s", "t", "h").outcome());
    final Path f = Files.writeString(dir.resolve("smtp.properties"), "host=smtp.x\nusername=u\n");
    assertEquals(Mailer.Outcome.NOT_CONFIGURED, new Mailer(f).send("s", "t", "h").outcome());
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

  @Test
  @DisplayName("sends HTML with a text part over STARTTLS, from and to the account by default")
  void sends() throws Exception {
    final Path f =
        Files.writeString(
            dir.resolve("smtp.properties"),
            "host=smtp.mail.me.com\nusername=me@icloud.com\npassword=secret\n");
    final JavaMailSenderImpl sender = spy(new JavaMailSenderImpl());
    org.mockito.Mockito.doNothing().when(sender).send(any(MimeMessage.class));
    final Mailer.Result r = mailer(f, sender).send("Subject", "text", "<p>html</p>");
    assertEquals(Mailer.Outcome.SENT, r.outcome());
    final ArgumentCaptor<MimeMessage> m = ArgumentCaptor.forClass(MimeMessage.class);
    verify(sender).send(m.capture());
    assertEquals("Subject", m.getValue().getSubject());
    assertEquals("me@icloud.com", m.getValue().getAllRecipients()[0].toString());
    assertEquals(587, sender.getPort());
    assertEquals("true", sender.getJavaMailProperties().getProperty("mail.smtp.starttls.enable"));
  }

  @Test
  @DisplayName("a refusal, a bad address or a bad port is a failure without the password")
  void failures() throws Exception {
    final Path f =
        Files.writeString(
            dir.resolve("smtp.properties"),
            "host=h\nusername=u@x\npassword=secret\nport=465\nstarttls=false\nto=a@b\nfrom=c@d\n");
    final JavaMailSenderImpl sender = spy(new JavaMailSenderImpl());
    doThrow(new MailSendException("refused")).when(sender).send(any(MimeMessage.class));
    final Mailer.Result r = mailer(f, sender).send("s", "t", "h");
    assertEquals(Mailer.Outcome.FAILED, r.outcome());
    assertTrue(r.detail().contains("refused") && !r.detail().contains("secret"));
    assertEquals("false", sender.getJavaMailProperties().getProperty("mail.smtp.starttls.enable"));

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
    final Path f =
        Files.writeString(
            dir.resolve("smtp.properties"), "host=h\nusername=u@x\npassword-file=" + token + "\n");
    final JavaMailSenderImpl sender = spy(new JavaMailSenderImpl());
    org.mockito.Mockito.doNothing().when(sender).send(any(MimeMessage.class));
    assertEquals(Mailer.Outcome.SENT, mailer(f, sender).send("s", "t", "h").outcome());
    assertEquals("secret", sender.getPassword());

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
}
