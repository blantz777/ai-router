package com.lantz.airouter.music;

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
