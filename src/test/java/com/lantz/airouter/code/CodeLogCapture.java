package com.lantz.airouter.code;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.slf4j.LoggerFactory;

/** Captures one class's log events for a test; close it to detach. */
final class CodeLogCapture implements AutoCloseable {

  private final Logger logger;
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

  CodeLogCapture(final Class<?> type) {
    logger = (Logger) LoggerFactory.getLogger(type);
    appender.start();
    logger.addAppender(appender);
  }

  /** The events logged so far whose message starts with {@code prefix}. */
  List<ILoggingEvent> events(final String prefix) {
    return appender.list.stream().filter(e -> e.getMessage().startsWith(prefix)).toList();
  }

  @Override
  public void close() {
    logger.detachAppender(appender);
  }
}
