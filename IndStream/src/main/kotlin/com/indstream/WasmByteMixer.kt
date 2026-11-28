package com.indstream

/**
 * Minimal interpreter for the tiny player WASM blobs used by some embeds. Only the
 * integer and memory opcodes those blobs contain are implemented.
 */
object WasmByteMixer {

    fun xorKey(payload: ByteArray): ByteArray? {
        val module = Module(payload)
        val pointer = module.call("_c", intArrayOf())
        if (pointer <= 0 || pointer + 32 > module.memory.size) return null
        return module.memory.copyOfRange(pointer, pointer + 32)
    }

    fun mix(payload: ByteArray, parts: List<ByteArray>, seed: Int): ByteArray {
        val module = Module(payload)
        val len = parts.firstOrNull()?.size ?: return ByteArray(0)
        if (len <= 0) return ByteArray(0)
        val base = 1000
        if (base + parts.size * len > module.memory.size) return ByteArray(0)
        parts.forEachIndexed { index, part ->
            val copy = minOf(len, part.size)
            System.arraycopy(part, 0, module.memory, base + index * len, copy)
        }
        module.call("_s", intArrayOf(seed))
        module.call("_r", intArrayOf(base, base + len, base + 2 * len, base + 3 * len, len))
        return module.memory.copyOfRange(base + 3 * len, base + 4 * len)
    }

    private data class Body(val params: Int, val locals: Int, val code: ByteArray)

    private class Module(private val bytes: ByteArray) {
        val memory = ByteArray(64 * 1024)
        private val typeParams = ArrayList<Int>()
        private val funcTypes = ArrayList<Int>()
        private val bodies = ArrayList<Body>()
        private val exports = HashMap<String, Int>()
        private val globals = ArrayList<Int>()

        init {
            parse()
        }

        fun call(name: String, args: IntArray): Int {
            val index = exports[name] ?: return 0
            val body = bodies.getOrNull(index) ?: return 0
            val locals = IntArray(body.params + body.locals)
            args.copyInto(locals, endIndex = minOf(args.size, body.params))
            return execute(body.code, locals)
        }

        private fun parse() {
            if (bytes.size < 8 || bytes[0] != 0x00.toByte() || bytes[1] != 0x61.toByte() ||
                bytes[2] != 0x73.toByte() || bytes[3] != 0x6d.toByte()) return
            val cursor = Cursor(bytes, 8, bytes.size)
            while (cursor.pos < bytes.size) {
                val id = cursor.u8()
                val size = cursor.u32()
                val end = minOf(cursor.pos + size, bytes.size)
                when (id) {
                    1 -> parseTypes(cursor, end)
                    3 -> parseFunctions(cursor, end)
                    6 -> parseGlobals(cursor, end)
                    7 -> parseExports(cursor, end)
                    10 -> parseCode(cursor, end)
                    11 -> parseData(cursor, end)
                }
                cursor.pos = end
            }
        }

        private fun parseTypes(cursor: Cursor, end: Int) {
            val count = cursor.u32()
            repeat(count) {
                if (cursor.pos >= end || cursor.u8() != 0x60) return
                val params = cursor.u32()
                repeat(params) { cursor.u8() }
                val results = cursor.u32()
                repeat(results) { cursor.u8() }
                typeParams += params
            }
        }

        private fun parseFunctions(cursor: Cursor, end: Int) {
            val count = cursor.u32()
            repeat(count) {
                if (cursor.pos >= end) return
                funcTypes += cursor.u32()
            }
        }

        private fun parseGlobals(cursor: Cursor, end: Int) {
            val count = cursor.u32()
            repeat(count) {
                if (cursor.pos >= end) return
                cursor.u8()
                cursor.u8()
                var value = 0
                if (cursor.pos < end && cursor.u8() == 0x41) value = cursor.i32()
                if (cursor.pos < end) cursor.u8()
                globals += value
            }
        }

        private fun parseExports(cursor: Cursor, end: Int) {
            val count = cursor.u32()
            repeat(count) {
                if (cursor.pos >= end) return
                val name = cursor.name()
                val kind = cursor.u8()
                val index = cursor.u32()
                if (kind == 0) exports[name] = index
            }
        }

        private fun parseCode(cursor: Cursor, end: Int) {
            val count = cursor.u32()
            repeat(count) {
                if (cursor.pos >= end) return
                val size = cursor.u32()
                val bodyEnd = minOf(cursor.pos + size, end)
                val localCount = cursor.u32()
                var locals = 0
                repeat(localCount) {
                    val n = cursor.u32()
                    cursor.u8()
                    locals += n
                }
                val code = bytes.copyOfRange(cursor.pos, bodyEnd)
                val params = typeParams.getOrElse(funcTypes.getOrElse(bodies.size) { 0 }) { 0 }
                bodies += Body(params, locals, code)
                cursor.pos = bodyEnd
            }
        }

        private fun parseData(cursor: Cursor, end: Int) {
            val count = cursor.u32()
            repeat(count) {
                if (cursor.pos >= end) return
                val flags = cursor.u32()
                if (flags == 1) {
                    val len = cursor.u32()
                    cursor.pos = minOf(cursor.pos + len, end)
                    return@repeat
                }
                if (flags == 2) cursor.u32()
                var offset = 0
                if (cursor.pos < end && cursor.u8() == 0x41) offset = cursor.i32()
                if (cursor.pos < end) cursor.u8()
                val len = cursor.u32()
                val copy = minOf(len, end - cursor.pos, memory.size - offset)
                if (copy > 0) System.arraycopy(bytes, cursor.pos, memory, offset, copy)
                cursor.pos = minOf(cursor.pos + len, end)
            }
        }

        private fun execute(code: ByteArray, locals: IntArray): Int {
            val stack = IntArray(512)
            var sp = 0
            val labels = ArrayList<Label>()
            var pc = 0
            var steps = 0
            while (pc < code.size) {
                if (++steps > 1_000_000) return 0
                val op = code[pc].toInt() and 0xff
                when (op) {
                    0x02, 0x03 -> {
                        val isLoop = op == 0x03
                        val start = skipBlockType(code, pc + 1)
                        labels += Label(isLoop, start, matchingEnd(code, start), sp)
                        pc = start
                        continue
                    }
                    0x0b -> if (labels.isNotEmpty()) labels.removeAt(labels.size - 1)
                    0x0c, 0x0d -> {
                        pc++
                        val depth = readU32(code, pc).also { pc = it.second }.first
                        val take = op == 0x0c || (sp > 0 && stack[--sp] != 0)
                        if (take) {
                            val target = labels.size - 1 - depth
                            val label = labels.getOrNull(target)
                            if (label == null) {
                                pc = code.size
                            } else {
                                sp = label.stack
                                val keep = if (label.loop) target + 1 else target
                                while (labels.size > keep) labels.removeAt(labels.size - 1)
                                pc = if (label.loop) label.start else label.end
                                continue
                            }
                        } else {
                            pc--
                        }
                    }
                    0x0f -> return if (sp > 0) stack[sp - 1] else 0
                    0x1a -> if (sp > 0) sp--
                    0x20 -> {
                        pc++
                        val idx = readU32(code, pc).also { pc = it.second - 1 }.first
                        stack[sp++] = locals.getOrElse(idx) { 0 }
                    }
                    0x21 -> {
                        pc++
                        val idx = readU32(code, pc).also { pc = it.second - 1 }.first
                        if (sp > 0) locals[idx] = stack[--sp]
                    }
                    0x22 -> {
                        pc++
                        val idx = readU32(code, pc).also { pc = it.second - 1 }.first
                        if (sp > 0) locals[idx] = stack[sp - 1]
                    }
                    0x23 -> {
                        pc++
                        val idx = readU32(code, pc).also { pc = it.second - 1 }.first
                        stack[sp++] = globals.getOrElse(idx) { 0 }
                    }
                    0x24 -> {
                        pc++
                        val idx = readU32(code, pc).also { pc = it.second - 1 }.first
                        if (sp > 0) globals[idx] = stack[--sp]
                    }
                    0x28 -> loadInt(code, pc, stack, sp).let { pc = it.first; sp = it.second }
                    0x2d -> loadByte(code, pc, stack, sp).let { pc = it.first; sp = it.second }
                    0x36 -> storeInt(code, pc, stack, sp).let { pc = it.first; sp = it.second }
                    0x3a -> storeByte(code, pc, stack, sp).let { pc = it.first; sp = it.second }
                    0x41 -> {
                        pc++
                        val value = readI32(code, pc).also { pc = it.second - 1 }.first
                        stack[sp++] = value
                    }
                    0x45 -> if (sp > 0) stack[sp - 1] = if (stack[sp - 1] == 0) 1 else 0
                    0x46, 0x47, 0x48, 0x49, 0x4a, 0x4b, 0x4c, 0x4d, 0x4e, 0x4f -> {
                        if (sp >= 2) {
                            val b = stack[--sp]
                            val a = stack[sp - 1]
                            stack[sp - 1] = compare(op, a, b)
                        }
                    }
                    0x6a -> if (sp >= 2) { val b = stack[--sp]; stack[sp - 1] += b }
                    0x6b -> if (sp >= 2) { val b = stack[--sp]; stack[sp - 1] -= b }
                    0x6c -> if (sp >= 2) { val b = stack[--sp]; stack[sp - 1] *= b }
                    0x71 -> if (sp >= 2) { val b = stack[--sp]; stack[sp - 1] = stack[sp - 1] and b }
                    0x72 -> if (sp >= 2) { val b = stack[--sp]; stack[sp - 1] = stack[sp - 1] or b }
                    0x73 -> if (sp >= 2) { val b = stack[--sp]; stack[sp - 1] = stack[sp - 1] xor b }
                    0x74 -> if (sp >= 2) { val b = stack[--sp]; stack[sp - 1] = stack[sp - 1] shl (b and 31) }
                    0x75 -> if (sp >= 2) { val b = stack[--sp]; stack[sp - 1] = stack[sp - 1] shr (b and 31) }
                    0x76 -> if (sp >= 2) { val b = stack[--sp]; stack[sp - 1] = stack[sp - 1] ushr (b and 31) }
                }
                pc++
            }
            return if (sp > 0) stack[sp - 1] else 0
        }

        private fun loadInt(code: ByteArray, pc: Int, stack: IntArray, sp: Int): Pair<Int, Int> {
            val (offset, next) = memoryOffset(code, pc)
            val addr = (stack[sp - 1] + offset) and 0xffff
            val value = (memory[addr].toInt() and 0xff) or ((memory[addr + 1].toInt() and 0xff) shl 8) or
                ((memory[addr + 2].toInt() and 0xff) shl 16) or ((memory[addr + 3].toInt() and 0xff) shl 24)
            stack[sp - 1] = value
            return (next - 1) to sp
        }

        private fun loadByte(code: ByteArray, pc: Int, stack: IntArray, sp: Int): Pair<Int, Int> {
            val (offset, next) = memoryOffset(code, pc)
            val addr = (stack[sp - 1] + offset) and 0xffff
            stack[sp - 1] = memory[addr].toInt() and 0xff
            return (next - 1) to sp
        }

        private fun storeInt(code: ByteArray, pc: Int, stack: IntArray, sp: Int): Pair<Int, Int> {
            val (offset, next) = memoryOffset(code, pc)
            val value = stack[sp - 1]
            val addr = (stack[sp - 2] + offset) and 0xffff
            memory[addr] = value.toByte()
            memory[addr + 1] = (value ushr 8).toByte()
            memory[addr + 2] = (value ushr 16).toByte()
            memory[addr + 3] = (value ushr 24).toByte()
            return (next - 1) to (sp - 2)
        }

        private fun storeByte(code: ByteArray, pc: Int, stack: IntArray, sp: Int): Pair<Int, Int> {
            val (offset, next) = memoryOffset(code, pc)
            val addr = (stack[sp - 2] + offset) and 0xffff
            memory[addr] = stack[sp - 1].toByte()
            return (next - 1) to (sp - 2)
        }

        private fun memoryOffset(code: ByteArray, pc: Int): Pair<Int, Int> {
            var pos = pc + 1
            readU32(code, pos).also { pos = it.second }
            val offset = readU32(code, pos).also { pos = it.second }.first
            return offset to pos
        }
    }

    private data class Label(val loop: Boolean, val start: Int, val end: Int, val stack: Int)

    private fun matchingEnd(code: ByteArray, start: Int): Int {
        var depth = 1
        var pc = start
        while (pc < code.size) {
            val op = code[pc].toInt() and 0xff
            when (op) {
                0x02, 0x03, 0x04 -> {
                    depth++
                    pc = skipBlockType(code, pc + 1)
                }
                0x0b -> {
                    depth--
                    pc++
                    if (depth == 0) return pc
                }
                else -> pc = skipImmediate(code, pc)
            }
        }
        return code.size
    }

    private fun skipBlockType(code: ByteArray, pc: Int): Int = pc + 1

    private fun skipImmediate(code: ByteArray, pc: Int): Int {
        val op = code[pc].toInt() and 0xff
        return when (op) {
            0x20, 0x21, 0x22, 0x23, 0x24, 0x0c, 0x0d, 0x10 -> readU32(code, pc + 1).second
            0x41 -> readI32(code, pc + 1).second
            0x28, 0x29, 0x2a, 0x2b, 0x2c, 0x2d, 0x2e, 0x2f, 0x30, 0x31, 0x32, 0x33,
            0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x3b, 0x3c, 0x3d, 0x3e ->
                readU32(code, readU32(code, pc + 1).second).second
            else -> pc + 1
        }
    }

    private fun compare(op: Int, a: Int, b: Int): Int {
        val ua = a.toLong() and 0xffffffffL
        val ub = b.toLong() and 0xffffffffL
        return when (op) {
            0x46 -> if (a == b) 1 else 0
            0x47 -> if (a != b) 1 else 0
            0x48 -> if (a < b) 1 else 0
            0x49 -> if (ua < ub) 1 else 0
            0x4a -> if (a > b) 1 else 0
            0x4b -> if (ua > ub) 1 else 0
            0x4c -> if (a <= b) 1 else 0
            0x4d -> if (ua <= ub) 1 else 0
            0x4e -> if (a >= b) 1 else 0
            0x4f -> if (ua >= ub) 1 else 0
            else -> 0
        }
    }

    private class Cursor(val bytes: ByteArray, var pos: Int, val end: Int) {
        fun u8(): Int = if (pos < end) bytes[pos++].toInt() and 0xff else 0

        fun u32(): Int {
            var result = 0
            var shift = 0
            while (pos < end && shift < 35) {
                val b = u8()
                result = result or ((b and 0x7f) shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            return result
        }

        fun i32(): Int {
            var result = 0
            var shift = 0
            var b: Int
            do {
                b = u8()
                result = result or ((b and 0x7f) shl shift)
                shift += 7
            } while (b and 0x80 != 0 && shift < 35)
            if (shift < 32 && b and 0x40 != 0) result = result or (-1 shl shift)
            return result
        }

        fun name(): String {
            val len = u32()
            val start = pos
            pos = minOf(pos + len, end)
            return String(bytes, start, pos - start, Charsets.UTF_8)
        }
    }

    private fun readU32(code: ByteArray, start: Int): Pair<Int, Int> {
        var result = 0
        var shift = 0
        var pos = start
        while (pos < code.size) {
            val b = code[pos++].toInt() and 0xff
            result = result or ((b and 0x7f) shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        return result to pos
    }

    private fun readI32(code: ByteArray, start: Int): Pair<Int, Int> {
        var result = 0
        var shift = 0
        var pos = start
        var b: Int
        do {
            b = code[pos++].toInt() and 0xff
            result = result or ((b and 0x7f) shl shift)
            shift += 7
        } while (b and 0x80 != 0 && pos < code.size)
        if (shift < 32 && b and 0x40 != 0) result = result or (-1 shl shift)
        return result to pos
    }
}
