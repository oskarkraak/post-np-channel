package pnpc.entropycheck.core

import java.io.OutputStream
import kotlin.math.floor

/**
 * Toeplitz-hashing randomness extractor, in its Hankel form: output bit i is the parity of
 * (seed[i .. i + n - 1] AND input). Hankel matrices are Toeplitz matrices with the columns reversed,
 * so they form the same universal hash family. By the leftover hash lemma, m output bits are within
 * epsilon of uniform when the input block has at least m + 2 log2(1/epsilon) bits of min-entropy.
 *
 * Bits are stored little-endian: bit b of the stream is bit (b % 64) of word b / 64.
 */
class ToeplitzExtractor(val inputBits: Int, val outputBits: Int, seed: LongArray) {
    private val inputWords = inputBits / 64
    private val s: LongArray

    init {
        require(inputBits > 0 && inputBits % 64 == 0) { "input size must be a multiple of 64 bits" }
        require(outputBits in 1..inputBits) { "output must be 1..input bits" }
        require(seed.size >= seedWords(inputBits, outputBits)) { "seed too short" }
        s = seed.copyOf(seedWords(inputBits, outputBits))
    }

    val outputWords: Int get() = (outputBits + 63) / 64

    /** Writes [outputBits] bits into [out], which must have [outputWords] words; other bits are cleared. */
    fun extract(x: LongArray, out: LongArray) {
        require(x.size >= inputWords && out.size >= outputWords)
        out.fill(0L, 0, outputWords)
        for (i in 0 until outputBits) {
            val w0 = i ushr 6
            val r = i and 63
            var acc = 0L
            if (r == 0) {
                for (j in 0 until inputWords) acc = acc xor (s[w0 + j] and x[j])
            } else {
                val l = 64 - r
                for (j in 0 until inputWords) {
                    val win = (s[w0 + j] ushr r) or (s[w0 + j + 1] shl l)
                    acc = acc xor (win and x[j])
                }
            }
            if (java.lang.Long.bitCount(acc) and 1 == 1) out[w0] = out[w0] or (1L shl r)
        }
    }

    companion object {
        /** Seed words needed: n + m - 1 seed bits, plus one word of padding for the shifted reads. */
        fun seedWords(inputBits: Int, outputBits: Int): Int = (inputBits + outputBits - 1 + 63) / 64 + 1

        /** Output bits for a block with [blockEntropy] bits of min-entropy, at distance 2^-[securityBits]. */
        fun outputBitsFor(blockEntropy: Double, securityBits: Int = 64): Int =
            floor(blockEntropy - 2.0 * securityBits).toInt()
    }
}

/** Packs samples of a fixed bit width into blocks of [blockBits] bits and hands each full block on. */
class BitPacker(private val blockBits: Int, private val onBlock: (LongArray) -> Unit) {
    init {
        require(blockBits > 0 && blockBits % 64 == 0)
    }

    private var block = LongArray(blockBits / 64)
    private var pos = 0

    fun add(sample: Int, bits: Int) {
        var v = sample.toLong() and ((1L shl bits) - 1)
        var left = bits
        while (left > 0) {
            val word = pos ushr 6
            val off = pos and 63
            val take = minOf(left, 64 - off)
            block[word] = block[word] or ((v and ((1L shl take) - 1)) shl off)
            v = v ushr take
            left -= take
            pos += take
            if (pos == blockBits) {
                onBlock(block)
                block = LongArray(blockBits / 64)
                pos = 0
            }
        }
    }

    /** Drops a partly filled block, for example after a failed health test. */
    fun discardPartial() {
        block.fill(0L)
        pos = 0
    }
}

/** Appends bit strings to a byte stream, stopping after [capBytes]. Thread-safe. */
class BitWriter(private val out: OutputStream, private val capBytes: Long) {
    private var acc = 0L
    private var accBits = 0
    var bytesWritten = 0L
        private set

    @Synchronized
    fun write(words: LongArray, bits: Int) {
        if (bytesWritten >= capBytes) return
        for (i in 0 until bits) {
            val bit = (words[i ushr 6] ushr (i and 63)) and 1L
            acc = acc or (bit shl accBits)
            accBits++
            if (accBits == 8) {
                out.write(acc.toInt())
                acc = 0L
                accBits = 0
                bytesWritten++
                if (bytesWritten >= capBytes) return
            }
        }
    }

    @Synchronized
    fun close() {
        out.flush()
        out.close()
    }
}
