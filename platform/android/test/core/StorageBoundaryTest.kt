package com.mindtravel.reduction.platform.android.core

import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.*

/** Check compiled production code, including Kotlin inline runCatching and extension calls. */
class StorageBoundaryTest {
    private val root = "com/mindtravel/reduction/"
    private val recordings = root + "data/files/RecordingFiles"
    private fun methods(path: String): List<MethodNode> {
        val node = ClassNode()
        checkNotNull(javaClass.classLoader!!.getResourceAsStream(root + path + ".class")).use {
            ClassReader(it).accept(node,ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        }
        return node.methods
    }

    @Test fun historyReadErrorsCannotReturnAnEmptySnapshot() {
        val repository = methods("plugin/standard/chat/history/HistoryRepository")
        assertTrue(repository.single { it.name == "writeEntry" }.access and Opcodes.ACC_PRIVATE != 0)
        val loadPaths = repository.filter { it.name in setOf("load") }
        val textPaths = methods("runtime/api/io/TextFilesKt").filter { it.name == "readTextIfPresent" }
        val cardPaths = methods("plugin/standard/cards/CardRepository").filter { it.name in setOf("read","purpose") }
        assertTrue("HistoryRepository must still define load", loadPaths.isNotEmpty())
        assertTrue("TextFilesKt must still define readTextIfPresent", textPaths.isNotEmpty())
        assertTrue("CardRepository must still define read and purpose", cardPaths.isNotEmpty())
        val readPaths = loadPaths + textPaths + cardPaths
        for (method in readPaths) {
            for (handler in method.tryCatchBlocks) {
                if (handler.type == "java/nio/file/NoSuchFileException") continue
                assertFalse("${method.name} converts ${handler.type} into a normal return",
                    canReturn(handler.handler))
            }
        }
    }

    // Follow normal control flow from a handler. Compiler-generated close/finally paths rethrow.
    private fun canReturn(start: LabelNode): Boolean {
        val pending = ArrayDeque<AbstractInsnNode>()
        val visited = mutableSetOf<AbstractInsnNode>()
        pending.add(start)
        while (pending.isNotEmpty()) {
            val op = pending.removeLast()
            if (!visited.add(op)) continue
            if (op.opcode in Opcodes.IRETURN..Opcodes.RETURN) return true
            when (op) {
                is JumpInsnNode -> pending.add(op.label)
                is LookupSwitchInsnNode -> { pending.add(op.dflt); pending.addAll(op.labels) }
                is TableSwitchInsnNode -> { pending.add(op.dflt); pending.addAll(op.labels) }
            }
            if (op.opcode !in setOf(Opcodes.ATHROW,Opcodes.GOTO,Opcodes.LOOKUPSWITCH,Opcodes.TABLESWITCH))
                op.next?.let(pending::add)
        }
        return false
    }

    @Test fun microphoneWritersUseTheSharedAllocator() {
        val routes = mapOf("logging/audit/PersonalLog" to "audio","platform/android/audio/RecordingArchive" to "keep")
        for ((owner, entry) in routes) {
            val calls = methods(owner).filter { it.name == entry }.flatMap { it.calls() }
            assertTrue("$owner must publish through RecordingFiles",calls.any {
                it.owner == recordings && it.name.substringBefore('$') == "store"
            })
            assertFalse("$owner writes a recording directly",calls.any(::writesFile))
        }
        val capture = methods("platform/android/app/AppCore").single { it.name == "keepAudioForLog" }.calls()
        assertEquals(1,capture.count { it.owner == recordings && it.name == "allocate" })
        for ((owner,entry) in routes) {
            val call = capture.single { it.owner == root + owner && it.name == entry }
            assertTrue("Both copies must use the allocated recording",call.desc.contains("L" + recordings + "\$Recording;"))
        }
        assertFalse(capture.any(::writesFile))
    }

    private fun MethodNode.calls() = instructions.toArray().filterIsInstance<MethodInsnNode>()
    private fun writesFile(call: MethodInsnNode): Boolean = when {
        call.owner == "java/io/File" -> call.name in setOf("createNewFile","renameTo")
        call.owner in setOf("java/io/FileOutputStream","java/io/FileWriter","java/io/RandomAccessFile") -> call.name == "<init>"
        call.owner == "java/nio/file/Files" -> call.name.startsWith("write") ||
            call.name in setOf("move","copy","newOutputStream","createFile","createTempFile","newBufferedWriter","newByteChannel")
        call.owner.startsWith("kotlin/io/FilesKt") -> call.name.startsWith("write") || call.name.startsWith("copy")
        else -> false
    }
}
