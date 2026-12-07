package io.github.gmshield.exports.service;

import io.github.gmshield.vault.service.FileStore;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;
import java.util.UUID;

/**
 * An output stream that writes the file {@code fileId} of the owner into the encrypted file store as it goes, one
 * {@value #PIECE_BYTES}-byte piece at a time ({@link FileStore#writePiece}), the last one shorter: memory holds one
 * piece at most, whatever is written. {@link #close} writes the last piece. Not thread-safe.
 */
final class PieceOutputStream extends OutputStream {

    /** A piece of the file store, as an upload's and a job output's (4 MiB). */
    static final int PIECE_BYTES = 4 * 1024 * 1024;

    private final FileStore files;
    private final UUID owner;
    private final UUID fileId;
    private final byte[] buffer;
    private int filled;
    private int pieces;
    private long size;
    private boolean closed;

    PieceOutputStream(FileStore files, UUID owner, UUID fileId) {
        this(files, owner, fileId, PIECE_BYTES);
    }

    /** With pieces of {@code pieceBytes} (the tests' small pieces). */
    PieceOutputStream(FileStore files, UUID owner, UUID fileId, int pieceBytes) {
        if (pieceBytes < 1) {
            throw new IllegalArgumentException("a piece holds 1 byte or more");
        }
        this.files = Objects.requireNonNull(files, "files");
        this.owner = Objects.requireNonNull(owner, "owner");
        this.fileId = Objects.requireNonNull(fileId, "fileId");
        this.buffer = new byte[pieceBytes];
    }

    @Override
    public void write(int b) throws IOException {
        open();
        buffer[filled++] = (byte) b;
        size++;
        if (filled == buffer.length) {
            flushPiece();
        }
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        open();
        int at = offset;
        int left = length;
        while (left > 0) {
            int taken = Math.min(left, buffer.length - filled);
            System.arraycopy(bytes, at, buffer, filled, taken);
            filled += taken;
            at += taken;
            left -= taken;
            size += taken;
            if (filled == buffer.length) {
                flushPiece();
            }
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        if (filled > 0) {
            flushPiece();
        }
        closed = true;
    }

    /** The bytes written. */
    long size() {
        return size;
    }

    /** The pieces stored so far (all of them once closed). */
    int pieces() {
        return pieces;
    }

    private void flushPiece() {
        byte[] piece = filled == buffer.length ? buffer : java.util.Arrays.copyOf(buffer, filled);
        files.writePiece(owner, fileId, pieces, piece);
        pieces++;
        filled = 0;
    }

    private void open() throws IOException {
        if (closed) {
            throw new IOException("stream closed");
        }
    }
}
