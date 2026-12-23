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

import org.jspecify.annotations.Nullable;

/**
 * One song to make.
 *
 * @param prompt the style: genre, instruments, voice, mood
 * @param lyrics the words, with {@code [Verse]}-style section tags
 * @param seconds the length
 * @param bpm the tempo, or null for the model's choice
 * @param format mp3, wav or flac
 */
record Song(String prompt, String lyrics, int seconds, @Nullable Integer bpm, String format) {}
