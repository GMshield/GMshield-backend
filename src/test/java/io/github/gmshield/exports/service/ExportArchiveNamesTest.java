package io.github.gmshield.exports.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The archive's folder names (Story 8.6 part B): safe on every file system, and unique where they meet. */
class ExportArchiveNamesTest {

    @Test
    void aNameBecomesOneSafeFolder() {
        assertThat(ExportArchive.safe("Espada/Longa", "artefato")).isEqualTo("Espada_Longa");
        assertThat(ExportArchive.safe("a\\b:c*d?e\"f<g>h|i", "x")).isEqualTo("a_b_c_d_e_f_g_h_i");
        assertThat(ExportArchive.safe("  ..Mesa   de\tsexta.. ", "x")).isEqualTo("Mesa de sexta");
        assertThat(ExportArchive.safe("../..", "artefato")).isEqualTo("_");
        assertThat(ExportArchive.safe("...", "artefato")).isEqualTo("artefato");
        assertThat(ExportArchive.safe(null, "campanha")).isEqualTo("campanha");
        assertThat(ExportArchive.safe("con", "x")).isEqualTo("_con");
        assertThat(ExportArchive.safe("Nul.txt", "x")).isEqualTo("_Nul.txt");
        for (String reserved : new String[] {"CONIN$", "conout$", "COM0", "lpt0", "COM\u00B9", "com\u00B2", "LPT\u00B3"}) {
            assertThat(ExportArchive.safe(reserved, "x")).as(reserved).isEqualTo("_" + reserved);
        }
        assertThat(ExportArchive.safe("COM10", "x")).isEqualTo("COM10");
        assertThat(ExportArchive.safe("linha\nquebrada", "x")).isEqualTo("linha quebrada");
        assertThat(ExportArchive.safe("é".repeat(80), "x")).hasSize(ExportArchive.NAME_MAX);
        assertThat(ExportArchive.safe("🐉".repeat(70), "x").codePointCount(0,
                ExportArchive.safe("🐉".repeat(70), "x").length())).isEqualTo(ExportArchive.NAME_MAX);
    }

    @Test
    void aNameAlreadyTakenGetsANumberIgnoringCase() {
        Set<String> taken = new HashSet<>();
        assertThat(ExportArchive.unique(taken, "Kael")).isEqualTo("Kael");
        assertThat(ExportArchive.unique(taken, "kael")).isEqualTo("kael (2)");
        assertThat(ExportArchive.unique(taken, "Kael")).isEqualTo("Kael (3)");
        assertThat(ExportArchive.unique(taken, "Lia")).isEqualTo("Lia");
        // A name at the cap is cut before its number, so the folder stays within the cap.
        String full = "\uD83D\uDC09".repeat(ExportArchive.NAME_MAX);
        assertThat(ExportArchive.unique(taken, full)).isEqualTo(full);
        String second = ExportArchive.unique(taken, full);
        assertThat(second).endsWith(" (2)");
        assertThat(second.codePointCount(0, second.length())).isEqualTo(ExportArchive.NAME_MAX);
    }

    @Test
    void aMaterialNameInTheReadmeShowsAsItself() {
        assertThat(ExportArchive.markdownText("*Livro* [1]\n# capa")).isEqualTo("\\*Livro\\* \\[1\\] \\# capa");
    }

    @Test
    void leadingAndTrailingDotsAndSpacesGoAndInnerOnesStay() {
        assertThat(ExportArchive.trimDotsAndSpaces(". .Livro. do .Mestre. .")).isEqualTo("Livro. do .Mestre");
        assertThat(ExportArchive.trimDotsAndSpaces(" . . ")).isEmpty();
        assertThat(ExportArchive.trimDotsAndSpaces("")).isEmpty();
        // Many dots and spaces with no other character: linear, unlike the regular expression it replaces.
        assertThat(ExportArchive.trimDotsAndSpaces(". ".repeat(50_000) + "x")).isEqualTo("x");
    }
}
