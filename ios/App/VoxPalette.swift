/// The design tokens' hex values (light, dark), Foundation-only so the contrast tests compile them as they ship.
/// Android uses the same table, in the same speaker order.
enum VoxPalette {
    struct Pair { let light: UInt32, dark: UInt32
        init(_ light: UInt32, _ dark: UInt32) { self.light = light; self.dark = dark } }

    static let bg = Pair(0xF8FAFC, 0x10151C)
    static let raised = Pair(0xFFFFFF, 0x18202B)
    static let fill = Pair(0xEEF2F6, 0x212B38)
    static let hairline = Pair(0xDCE2EA, 0x2C3848)
    static let ink = Pair(0x16202E, 0xDCE3EC)
    static let ink2 = Pair(0x525D6B, 0xA3ADBA)
    static let ink3 = Pair(0x647080, 0x8692A2)
    static let accent = Pair(0x2952C8, 0x7DA2FF)
    static let accentWash = Pair(0xE8EEFB, 0x1C2A47)
    static let record = Pair(0xC9353B, 0xFF6B6F)
    static let recordWash = Pair(0xFDECEC, 0x3A1F22)
    /// Text / glyphs on a solid accent or record fill: white in light, the page colour in dark (white fails on the light-blue / coral dark steps).
    static let onAccent = Pair(0xFFFFFF, 0x10151C)
    static let success = Pair(0x1E7A46, 0x63C78A)
    static let warning = Pair(0x8A5507, 0xE6B055)   // AA on its own 12 % pill wash too

    /// A status pill's wash, over an opaque `raised` backing whatever the row behind (12 % left the error pill at 4.15:1).
    static let pillWash = 0.08

    /// A speaker chip: its solid colour as text on this wash of the same colour.
    static let chipWash = 0.12

    /// Speaker slots 1…8 (no red: red is record / destruction only).
    static let speakers: [Pair] = [
        Pair(0x1D56B8, 0x6E9CF0), // blue
        Pair(0xA84616, 0xF2996B), // burnt orange
        Pair(0x1D7342, 0x63C78A), // forest green
        Pair(0x6E42B5, 0xB896F2), // violet
        Pair(0x8A5708, 0xE6B055), // ochre
        Pair(0x992B75, 0xE884C4), // plum
        Pair(0x0E6E73, 0x5AC8C8), // teal
        Pair(0x3F4BC2, 0x95A0F5), // indigo
    ]
}
