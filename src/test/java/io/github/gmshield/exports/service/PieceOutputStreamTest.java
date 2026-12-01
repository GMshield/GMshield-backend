package io.github.gmshield.exports.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import io.github.gmshield.shared.service.Ids;
import io.github.gmshield.vault.service.FileStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The archive's piece stream (Story 8.6 part B): full pieces as they fill, the last one shorter, once. */
class PieceOutputStreamTest {

    private final UUID owner = Ids.newId();
    private final UUID file = Ids.newId();
    private final List<byte[]> pieces = new ArrayList<>();
    private final FileStore files = mock(FileStore.class);

    PieceOutputStreamTest() {
        doAnswer(call -> {
            assertThat((int) call.getArgument(2)).isEqualTo(pieces.size());
            pieces.add(((byte[]) call.getArgument(3)).clone());
            return null;
        }).when(files).writePiece(eq(owner), eq(file), anyInt(), any(byte[].class));
    }

    @Test
    void writesFullPiecesAsTheyFillAndTheLastShorterOnClose() throws IOException {
        PieceOutputStream out = new PieceOutputStream(files, owner, file, 4);
        out.write(new byte[] {1, 2, 3});
        assertThat(pieces).isEmpty();
        out.write(new byte[] {4, 5, 6, 7, 8, 9, 10}, 0, 7);
        out.write(11);
        assertThat(pieces).hasSize(2);
        out.close();
        out.close();

        assertThat(pieces).hasSize(3);
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        pieces.forEach(joined::writeBytes);
        assertThat(joined.toByteArray()).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
        assertThat(pieces.get(2)).hasSize(3);
        assertThat(out.size()).isEqualTo(11);
        assertThat(out.pieces()).isEqualTo(3);
        assertThatThrownBy(() -> out.write(1)).isInstanceOf(IOException.class);
    }

    @Test
    void anExactMultipleLeavesNoEmptyLastPieceAndTheDefaultPieceIsFourMebibytes() throws IOException {
        PieceOutputStream out = new PieceOutputStream(files, owner, file, 2);
        out.write(new byte[] {1, 2, 3, 4});
        out.close();
        assertThat(pieces).hasSize(2);
        assertThat(PieceOutputStream.PIECE_BYTES).isEqualTo(4 * 1024 * 1024);
    }
}
