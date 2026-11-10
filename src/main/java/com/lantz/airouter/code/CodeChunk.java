package com.lantz.airouter.code;

/**
 * One searchable piece of a source file: a Java type header or method, or a section of another kind
 * of file.
 *
 * @param symbol what the piece is, e.g. {@code ClusterService.chat(ChatRequest, ChatSink)}, a
 *     Python {@code def} line or a Markdown heading; the file name when nothing better is known
 * @param kind {@code type}, {@code method}, {@code constructor} or {@code section}
 * @param startLine first line, 1-based
 * @param endLine last line, 1-based and inclusive
 * @param code the lines themselves
 */
public record CodeChunk(String symbol, String kind, int startLine, int endLine, String code) {}
