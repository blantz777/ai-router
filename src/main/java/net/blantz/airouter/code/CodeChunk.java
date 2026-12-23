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
package net.blantz.airouter.code;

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
