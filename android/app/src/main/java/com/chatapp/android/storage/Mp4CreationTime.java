package com.chatapp.android.storage;

import android.system.ErrnoException;
import android.system.Os;

import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Updates the creation time Android reads from the MP4 movie header. */
final class Mp4CreationTime {
    private static final int FILE_TYPE = 0x66747970;    // ftyp
    private static final int MOVIE = 0x6d6f6f76;        // moov
    private static final int MOVIE_HEADER = 0x6d766864; // mvhd
    private static final long MP4_EPOCH_OFFSET_SECONDS = 2_082_844_800L;
    private static final int MAX_BOX_HEADERS = 512;

    private Mp4CreationTime() { }

    static void setIfPresent(FileDescriptor file, long savedAtMillis) throws IOException {
        try {
            ByteBuffer buffer = ByteBuffer.allocate(Long.BYTES);
            Box fileBounds = new Box(0, Os.fstat(file).st_size);
            Box fileType = findBox(file, fileBounds, FILE_TYPE, buffer);
            if (fileType == null || fileType.length() < 8) return;
            Box movie = findBox(file, fileBounds, MOVIE, buffer);
            if (movie == null) return;
            Box header = findBox(file, movie, MOVIE_HEADER, buffer);
            if (header == null || header.length() < 100) return;

            int version = read(file, buffer, header.start(), 1).get() & 0xff;
            long seconds = savedAtMillis / 1000 + MP4_EPOCH_OFFSET_SECONDS;
            if (seconds <= 0) return;
            buffer.clear();
            if (version == 0 && seconds <= 0xffff_ffffL) {
                buffer.putInt((int) seconds);
            } else if (version == 1 && header.length() >= 112) {
                buffer.putLong(seconds);
            } else {
                return;
            }
            buffer.flip();

            long creationOffset = header.start() + Integer.BYTES; // skip version and flags
            while (buffer.hasRemaining()) {
                if (Os.pwrite(file, buffer, creationOffset + buffer.position()) <= 0) {
                    throw new IOException("Could not write the MP4 creation time.");
                }
            }
            Os.fsync(file);
        } catch (ErrnoException failure) {
            throw new IOException("Could not update the MP4 creation time.", failure);
        }
    }

    private static Box findBox(FileDescriptor file, Box parent, int wantedType, ByteBuffer buffer)
            throws IOException, ErrnoException {
        long offset = parent.start();
        for (int index = 0; index < MAX_BOX_HEADERS && parent.end() - offset >= 8; index++) {
            read(file, buffer, offset, 8);
            long size = Integer.toUnsignedLong(buffer.getInt());
            int type = buffer.getInt();
            int headerSize = 8;
            if (size == 1) {
                if (parent.end() - offset < 16) return null;
                size = read(file, buffer, offset + 8, 8).getLong();
                headerSize = 16;
            } else if (size == 0) {
                size = parent.end() - offset;
            }
            if (size < headerSize || size > parent.end() - offset) return null;
            if (type == wantedType) return new Box(offset + headerSize, offset + size);
            offset += size;
        }
        return null;
    }

    private static ByteBuffer read(FileDescriptor file, ByteBuffer buffer, long offset, int size)
            throws IOException, ErrnoException {
        buffer.clear();
        buffer.limit(size);
        while (buffer.hasRemaining()) {
            if (Os.pread(file, buffer, offset + buffer.position()) <= 0) {
                throw new EOFException("Incomplete MP4 box header.");
            }
        }
        buffer.flip();
        return buffer;
    }

    private record Box(long start, long end) {
        long length() { return end - start; }
    }
}
