import Foundation

@main enum Prime6ReviewTests {
    static func main() {
        var fails = 0
        func check(_ ok: Bool, _ msg: String) {
            if !ok { fails += 1; fputs("FAIL \(msg)\n", stderr) }
        }
        let p6s = ModelCard.load("prime6-2gb-v6")
        check(p6s.name == "prime6-2gb-v6", "prime6-2gb-v6 card")
        let gemma = ModelCard.load("gemma4-meeting-agent-zh")
        check(gemma.name == "gemma4-meeting-agent-zh", "gemma4-meeting-agent-zh card")
        check(ReaderGate.offered(physical: 4 << 30, minPhysical: ReaderGate.readAfterTranscriptionBelow, maxPhysical: 7 << 30), "4GiB offered below 7GiB")
        check(!ReaderGate.offered(physical: 4 << 30, minPhysical: 7 << 30, maxPhysical: 0), "4GiB not offered for 7GiB+")
        check(ReaderGate.offered(physical: 8 << 30, minPhysical: 7 << 30, maxPhysical: 0), "8GiB offered for 7GiB+")
        print(fails == 0 ? "prime6-review: all passed" : "prime6-review: \(fails) failed")
        exit(fails == 0 ? 0 : 1)
    }
}
