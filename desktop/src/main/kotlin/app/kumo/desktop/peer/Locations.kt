package app.kumo.desktop.peer

/**
 * Shared locations: the phone's own implementation (com.example.tuio.data.Locations, copied at
 * build time), so the message format can't drift between the two apps.
 */
typealias Locations = com.example.tuio.data.Locations

/**
 * A location as the linked phone sends it to the phone tab: "label\nurl" without the invisible
 * marker (the phone already said it is a location). Parsed with the same rules as a message.
 */
fun parsePlainLocation(text: String): com.example.tuio.data.Locations.Place? =
    Locations.parse(LOCATION_MARK + text.removePrefix("📍 "))

private const val LOCATION_MARK = "⁣⁡📍 "
