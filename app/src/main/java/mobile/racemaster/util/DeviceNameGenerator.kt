package mobile.racemaster.util

import java.security.MessageDigest
import java.util.UUID
import kotlin.random.Random

// Short, easy-to-say-aloud words — this name gets read out over a phone call or shouted
// across a car park, not typed, so it favours familiar words over uniqueness guarantees.
// Collisions are fine: the device's real join key is its UUID deviceId, this is purely a
// spoken/display identity.
internal val ADJECTIVES = listOf(
    "clever", "swift", "bright", "quiet", "bold", "happy", "gentle", "brave", "calm", "eager",
    "fuzzy", "jolly", "lively", "mighty", "nimble", "plucky", "sunny", "tidy", "witty", "zesty",
    "amber", "coral", "golden", "silver", "scarlet", "violet", "misty", "rusty", "dusty", "breezy",
    "daring", "cheerful", "cosy", "crisp", "dapper", "drowsy", "earnest", "feisty", "frosty", "glossy",
    "grand", "hardy", "hearty", "humble", "keen", "larky", "loyal", "merry", "noble", "perky",
    "plush", "proud", "rosy", "ruddy", "shiny", "sleek", "snug", "spry", "steady", "trusty",
    "gallant", "sturdy", "vivid", "chipper", "spirited", "wily", "genial", "radiant", "supple", "stalwart",
    "peppy", "bonny", "canny", "chirpy", "dashing", "jaunty", "nifty", "sprightly", "zippy", "zingy",
    "spiffy", "plummy", "comely", "dinky", "flashy", "frisky", "gutsy", "handy", "jazzy", "lucky",
    "mellow", "natty", "pert", "quaint", "saucy", "speedy", "sporty", "suave", "trim", "wiry",
)

internal val NOUNS = listOf(
    "cricket", "otter", "falcon", "badger", "heron", "sparrow", "beetle", "rabbit", "salmon", "raven",
    "wombat", "gecko", "puffin", "weasel", "marten", "linnet", "plover", "kestrel", "cygnet", "vole",
    "meadow", "harbour", "summit", "valley", "orchard", "thicket", "brook", "ridge", "hollow", "cove",
    "fox", "hare", "lynx", "robin", "magpie", "swallow", "wren", "finch", "stoat", "ferret",
    "dolphin", "seal", "osprey", "merlin", "harrier", "teal", "grouse", "wagtail", "dipper", "gull",
    "glen", "dale", "moor", "marsh", "grove", "knoll", "bay", "creek", "cliff", "dune",
    "swan", "stork", "crane", "egret", "curlew", "warbler", "siskin", "bunting", "vale", "fen",
    "copse", "heath", "crag", "tarn", "reef", "shoal", "delta", "isle", "cape", "spring",
    "viper", "cobra", "panther", "jaguar", "ibis", "toucan", "parrot", "condor", "beaver", "squirrel",
    "hedgehog", "mongoose", "ocelot", "panda", "koala", "wallaby", "kiwi", "emu", "pelican", "flamingo",
)

/** Generates a memorable "adjective-noun" device name, e.g. "clever-cricket". */
fun generateDeviceName(random: Random = Random.Default): String {
    val adjective = ADJECTIVES[random.nextInt(ADJECTIVES.size)]
    val noun = NOUNS[random.nextInt(NOUNS.size)]
    return "$adjective-$noun"
}

/**
 * The same "adjective-noun" name every time for the same [hardwareId], so a phone that loses its stored name (uninstall,
 * "Clear data", an instrumented-test run) comes back with the name it had. Pass the phone's `ANDROID_ID`: it survives an
 * uninstall and changes only on a factory reset. The words come from a SHA-256 of the id, not `hashCode()`, so the choice
 * never changes between runs or Kotlin versions. Changing either word list renames every phone that has not stored its name.
 */
fun deriveDeviceName(hardwareId: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest("racemaster-device-name:$hardwareId".toByteArray())
    // Four bytes each, as unsigned, so the modulo is never negative.
    fun word(offset: Int, size: Int): Int {
        var value = 0L
        for (i in 0 until 4) value = (value shl 8) or (digest[offset + i].toLong() and 0xFF)
        return (value % size).toInt()
    }
    return "${ADJECTIVES[word(0, ADJECTIVES.size)]}-${NOUNS[word(4, NOUNS.size)]}"
}

/** The device id for [hardwareId]: a name-based UUID, so it is stable for a phone and looks like the random ones. */
fun deriveDeviceId(hardwareId: String): String =
    UUID.nameUUIDFromBytes("racemaster-device-id:$hardwareId".toByteArray()).toString()

/**
 * `ANDROID_ID` is null on some builds, empty on others, and one old emulator/handset bug gave every phone the same value;
 * none of those can identify a phone, so they return null and the caller falls back to a random name/id.
 */
fun usableHardwareId(raw: String?): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() && it != KNOWN_DUPLICATE_ANDROID_ID }

private const val KNOWN_DUPLICATE_ANDROID_ID = "9774d56d682e549c"
