package top.wsdx233.r2droid.feature.project.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import top.wsdx233.r2droid.feature.project.data.ProjectEdit.Kind
import top.wsdx233.r2droid.feature.types.data.TypesJsonParser
import java.util.Base64

class EditJournalTest {
    @Test
    fun commentsRoundTripAsDataAtUnsignedAddresses() {
        val intended = "first; ?e not-a-command\n`literal` | $(literal) ☃\n "
        val command = ProjectEdit(Kind.COMMENT, 0xffff800000000024uL.toLong(), intended.replace("\n", "\r\n")).literalCommand()
        val (operation, address, argument) = command.split(' ', limit = 3)
        assertEquals("CCa", operation)
        assertEquals("0xffff800000000024", address)
        assertEquals(intended, Base64.getDecoder().decode(argument.removePrefix("base64:")).decodeToString())
        assertFalse('\n' in command)
        assertThrows(IllegalArgumentException::class.java) {
            ProjectEdit(Kind.COMMENT, -1, "never use the all-addresses sentinel").literalCommand()
        }
    }

    @Test
    fun storedArgumentsCannotSupplyR2SyntaxOrReopenExternalSources() {
        val invalidEdits = listOf(
            ProjectEdit(Kind.FUNCTION_NAME, 0x401000, "fake@0"),
            ProjectEdit(Kind.FUNCTION_NAME, 0x401000, "base64:bm90X3RoZV9uYW1l"),
            ProjectEdit(Kind.VARIABLE_TYPE, 0x401000, "local", "char*; ?e chained"),
            ProjectEdit(Kind.SIGNATURE, 0x401000, "void fake(); ?e chained"),
            ProjectEdit(Kind.TYPE_LINK, 0x401000, "Other = 0x42"),
            ProjectEdit(Kind.TYPE_DELETE, value = "*"),
            ProjectEdit(Kind.TYPE_DEFINE, value = "#include <external.h>"),
            ProjectEdit(Kind.TYPE_DEFINE, value = "%:include <external.h>"),
            ProjectEdit(Kind.TYPE_DEFINE, value = "struct Valid { int x; };\n?e new-frame")
        )
        invalidEdits.forEach { edit ->
            assertThrows(edit.kind.name, IllegalArgumentException::class.java) { edit.literalCommand() }
        }
    }

    @Test
    fun resolvedHeaderTypesKeepNestedMembersWithTheirDeclaration() {
        val imported = TypesJsonParser.splitExportedDeclarations("""
            struct Packet {
                uint8_t tag;
                uint8_t padding[3]; // gap
                uint32_t value;
            };
            typedef struct Packet Packet;
            enum State {
                Idle = 0,
                Ready = 1
            };
        """.trimIndent())
        assertEquals(listOf(
            "struct Packet { uint8_t tag; uint8_t padding[3]; uint32_t value; };",
            "typedef struct Packet Packet;",
            "enum State { Idle = 0, Ready = 1 };"
        ), imported.toList())
    }
}
