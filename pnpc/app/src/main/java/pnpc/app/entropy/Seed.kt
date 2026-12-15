package pnpc.app.entropy

/**
 * The extractor's fixed Toeplitz seed (design §5), published with the app like the seeds of
 * commercial quantum random number generators. The seed may be public: the extractor only needs it
 * to be independent of the camera noise, which can't adapt to it. 1,040 bytes, enough for 4,096
 * input bits and up to 4,096 output bits, generated once with the operating system's random
 * generator on the build machine on 2026-12-15.
 */
object Seed {
    private const val HEX =
        "62563e87faa7f0ebfbeffd08bc4f13a05a53aeb38b2bba0643bc8203755a6f23b285e75e2d766ebf04677c89f52ddc46" +
        "5c52c68919c6454e36bf36c0f4c17846be405bbe74e6cdcae77d015fc60d78b46bede862450063f60c36f555d2f17ec1" +
        "7bc066cb87cf5ae8e32b3530c3a6eca97d94d2288d545e09fe1ac25af49e6ea69785e90a4ee411f4f228b0f8ee19250d" +
        "9f0781b0a1829224830f70956956e2c5bb21fe0355b5c45bae63dd9c17a3de47159b2b92cb0233c69236dc6e37d78d09" +
        "ae577d05c9562ac31cfda5361b450613994f396076390ccf99ad0bc112490f25b056fd98f4f8ec95286399c564857841" +
        "282a3d6575a62a2ad6836ebb39fd22fc5084caf3f70047db51c6e0961a47b0060230901fcb66cc978cfc26d1c2dd5ba2" +
        "62d7930dc161cf09cd2062641b4ddd70b8368cc7e2424f1aee4253a40945c49a35b9f7de2a5f9f87786df1dbf4e2a55a" +
        "9d441a4923eb16dcc200f2732e1556d8fae201ff016507ffd11762b08d045487dd1dfbab58a3751032893b7cf3fac453" +
        "ebe0b0a95ae0c98cde118547e59a89fdfe9c62766ec7558fcf7f4b0d7068e93856ba5a78f069bd728c798a76fd2dbd5c" +
        "56e201191e47fbabc6afd1a41fa7c0c290f219f7d6b627fb03f65eb0aabf52859bbfb7582bf075b7e31aef7bb6514266" +
        "2d095f6bb197c6fe92ac3bcd61c87508fc97d37e5a584cf83945152893194e8f02c8ed979ac441eaf0a8329c18d12193" +
        "a43bbddef519899f6504374c87c4978fc696aa3f0a874454001e2ddf22a1044341c41346dda4a57123b119d72fe6de1a" +
        "a2ef72ffe907af32673398fed1e726b1072df9830b5df22fd8ea5ad7706719a7dbe801288d2d6a143f69df6e01935e1f" +
        "b1f8a1d69b259236930129bb09ee4887bc16bdd2359debb44a5cf6718012ac2a60b13900aa3451e7f21a7882bdda9022" +
        "b0cebaa37e121f9f5834f5cb8670296e0e51a16a4542366aa1262923ca8a3c1049f15a3de0e883bdffec071a594a67be" +
        "bad150fed1c96d4fbe2f7add4b28c55d44ffa1fe743f951bbb53d5fe308bf5290f0a24c2bfddc6d3e31e4971fd0304ee" +
        "bfa0b01c027d68c182eac3531148c833d67a90681889634a0b850cdc2f3710de909bbc000cb839ecd0c2ef3597ce3f0e" +
        "bc965c62a902b2d73def79c1cacc927b0cc268e95a229dc019b62712aa31f70e160e709b4c5708837be92c97a296d06a" +
        "b8626aec8b271f9cb29871755eb215b66f1a9c192ade4ff428c01585e8e536ca9b35139ed470c7e3fc5a92f6f2e40cc3" +
        "9947af2add2db86d1acb92ee67306448baf2cb175141581d5776d773a1b686546796066ef3abf466dbf8c72adc355fc8" +
        "57f0c5abe5474466558fc67b1ee756469c7af89e10fdb5b2edb10d749afa3325a373af4639d842170a112d9da66920d7" +
        "2104d4741c60a9b0e3448887e8c75c9cd96e14f7c9094b5014e6bcf6ec4efcf6"

    /** The seed as little-endian 64-bit words. */
    val words: LongArray by lazy {
        LongArray(HEX.length / 16) { i ->
            var v = 0L
            for (b in 7 downTo 0) {
                val byte = HEX.substring(i * 16 + 2 * b, i * 16 + 2 * b + 2).toInt(16).toLong()
                v = (v shl 8) or byte
            }
            v
        }
    }
}
