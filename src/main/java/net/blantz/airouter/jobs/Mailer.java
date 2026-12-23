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

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

/**
 * Sends a job's result by email (cluster-build#10's first channel). The settings are read from a
 * file on each send, so they can be added or changed without a restart, and are never logged:
 * {@code host}, {@code port} (587), {@code username}, {@code password} (an app-specific password)
 * or {@code password-file} (a file holding only it, so the settings file holds no secret; {@code
 * ~/} is the home folder), {@code from} (the username), {@code to} (the username), {@code starttls}
 * (true).
 */
class Mailer {

  /** What a send did. */
  enum Outcome {
    /** Sent. */
    SENT,
    /** No settings file, or one without host, username or password: nothing sent. */
    NOT_CONFIGURED,
    /** The server refused or couldn't be reached. */
    FAILED
  }

  /**
   * A send's outcome.
   *
   * @param outcome what happened
   * @param detail why, for a failure ({@code ""} otherwise); never the password
   */
  record Result(Outcome outcome, String detail) {}

  private final Path settings;

  Mailer(final Path settings) {
    this.settings = settings;
  }

  /**
   * Sends an HTML email with a plain-text alternative.
   *
   * @param subject the subject
   * @param text the plain text
   * @param html the HTML
   * @return what happened
   */
  Result send(final String subject, final String text, final String html) {
    final Properties p = new Properties();
    if (!Files.isRegularFile(settings)) return new Result(Outcome.NOT_CONFIGURED, "");
    try (Reader in = Files.newBufferedReader(settings, StandardCharsets.UTF_8)) {
      p.load(in);
    } catch (IOException e) {
      return new Result(Outcome.FAILED, "can't read " + settings + ": " + e.getMessage());
    }
    final String host = p.getProperty("host", "").strip();
    final String user = p.getProperty("username", "").strip();
    final String password;
    try {
      password = password(p);
    } catch (IOException e) {
      return new Result(Outcome.FAILED, "can't read the password file: " + e.getMessage());
    }
    if (host.isEmpty() || user.isEmpty() || password.isEmpty()) {
      return new Result(Outcome.NOT_CONFIGURED, "");
    }
    final JavaMailSenderImpl sender = sender();
    sender.setHost(host);
    sender.setUsername(user);
    sender.setPassword(password);
    sender.setDefaultEncoding("UTF-8");
    try {
      sender.setPort(Integer.parseInt(p.getProperty("port", "587").strip()));
    } catch (NumberFormatException e) {
      return new Result(Outcome.FAILED, "port is not a number");
    }
    final boolean starttls = !"false".equalsIgnoreCase(p.getProperty("starttls", "true").strip());
    final Properties javaMail = sender.getJavaMailProperties();
    javaMail.put("mail.smtp.auth", "true");
    javaMail.put("mail.smtp.starttls.enable", String.valueOf(starttls));
    javaMail.put("mail.smtp.starttls.required", String.valueOf(starttls));
    javaMail.put("mail.smtp.connectiontimeout", "15000");
    javaMail.put("mail.smtp.timeout", "30000");
    javaMail.put("mail.smtp.writetimeout", "30000");
    try {
      final MimeMessage message = sender.createMimeMessage();
      final MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
      helper.setFrom(p.getProperty("from", user).strip());
      helper.setTo(p.getProperty("to", user).strip());
      helper.setSubject(subject);
      helper.setText(text, html);
      sender.send(message);
      return new Result(Outcome.SENT, "");
    } catch (MessagingException | MailException e) {
      return new Result(Outcome.FAILED, e.getClass().getSimpleName() + ": " + e.getMessage());
    }
  }

  /** The password: {@code password}, else the contents of {@code password-file}. */
  private static String password(final Properties p) throws IOException {
    final String inline = p.getProperty("password", "").strip();
    final String file = p.getProperty("password-file", "").strip();
    if (!inline.isEmpty() || file.isEmpty()) return inline;
    final Path path =
        Path.of(file.startsWith("~/") ? System.getProperty("user.home") + file.substring(1) : file);
    return Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8).strip() : "";
  }

  /** The sender (a test seam). */
  JavaMailSenderImpl sender() {
    return new JavaMailSenderImpl();
  }
}
