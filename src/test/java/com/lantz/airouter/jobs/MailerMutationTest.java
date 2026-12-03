package com.lantz.airouter.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.javamail.JavaMailSenderImpl;

@DisplayName("Mailer (edges)")
class MailerMutationTest {

  @TempDir Path dir;

  private static JavaMailSenderImpl quiet() {
    final JavaMailSenderImpl sender = spy(new JavaMailSenderImpl());
    org.mockito.Mockito.doNothing().when(sender).send(any(MimeMessage.class));
    return sender;
  }

  private Mailer mailer(final Path settings, final JavaMailSenderImpl sender) {
    return new Mailer(settings) {
      @Override
      JavaMailSenderImpl sender() {
        return sender;
      }
    };
  }

  @Test
  @DisplayName("no host or no username is not configured")
  void missingAccount() throws Exception {
    final Path f = dir.resolve("smtp.properties");
    Files.writeString(f, "username=u@x\npassword=p\n");
    assertEquals(Mailer.Outcome.NOT_CONFIGURED, mailer(f, quiet()).send("s", "t", "h").outcome());
    Files.writeString(f, "host=h\npassword=p\n");
    assertEquals(Mailer.Outcome.NOT_CONFIGURED, mailer(f, quiet()).send("s", "t", "h").outcome());
  }

  @Test
  @DisplayName("the sender gets the account, and the message its sender and both parts")
  void message() throws Exception {
    final Path f =
        Files.writeString(
            dir.resolve("smtp.properties"),
            "host=smtp.x\nusername=u@x\npassword=inline\npassword-file="
                + Files.writeString(dir.resolve("pw"), "fromfile")
                + "\nfrom=c@d\n");
    final JavaMailSenderImpl sender = quiet();
    assertEquals(
        Mailer.Outcome.SENT, mailer(f, sender).send("S", "plain body", "<p>h</p>").outcome());
    assertEquals("smtp.x", sender.getHost());
    assertEquals("u@x", sender.getUsername());
    assertEquals("inline", sender.getPassword());
    assertEquals("UTF-8", sender.getDefaultEncoding());
    final ArgumentCaptor<MimeMessage> m = ArgumentCaptor.forClass(MimeMessage.class);
    verify(sender).send(m.capture());
    assertEquals("c@d", m.getValue().getFrom()[0].toString());
    m.getValue().saveChanges();
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    m.getValue().writeTo(out);
    final String raw = out.toString(StandardCharsets.UTF_8);
    assertTrue(raw.contains("plain body"));
    assertTrue(raw.contains("<p>h</p>"));
  }

  @Test
  @DisplayName("a password file under ~/ is read from the home folder")
  void homePasswordFile() throws Exception {
    Files.writeString(dir.resolve("pw"), "secret-from-home\n");
    final Path f =
        Files.writeString(
            dir.resolve("smtp.properties"), "host=h\nusername=u@x\npassword-file=~/pw\n");
    final String home = System.getProperty("user.home");
    System.setProperty("user.home", dir.toString());
    try {
      final JavaMailSenderImpl sender = quiet();
      assertEquals(Mailer.Outcome.SENT, mailer(f, sender).send("s", "t", "h").outcome());
      assertEquals("secret-from-home", sender.getPassword());
    } finally {
      System.setProperty("user.home", home);
    }
  }
}
