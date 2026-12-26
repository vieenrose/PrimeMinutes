import Foundation

@main enum Prime6ReviewTests {
    static func main() {
        var fails = 0
        func check(_ ok: Bool, _ msg: String) {
            if !ok { fails += 1; fputs("FAIL \(msg)\n", stderr) }
        }
        let p6s = ModelCard.load("prime6-2gb-v6")
        check(p6s.name == "prime6-2gb-v6", "prime6-2gb-v6 card")
        let rc2 = ModelCard.load("prime6-v2-rc2")
        check(rc2.name == "prime6-v2-rc2" && rc2.askContext == 4096 && rc2.template.stopIds == [1, 106], "prime6-v2-rc2 card and 4k Ask context")
        check(rc2.askSampler.dryBreakers.contains("["), "prime6-v2-rc2 Ask keeps [ DRY breaker for [[k]] citations")
        check(ReaderChoiceGate.base == "prime6-v2-rc2", "ReaderChoiceGate base is RC2")
        check(ReaderGate.offered(physical: 4 << 30, minPhysical: ReaderGate.readAfterTranscriptionBelow, maxPhysical: 7 << 30), "4GiB offered below 7GiB")
        check(!ReaderGate.offered(physical: 4 << 30, minPhysical: 7 << 30, maxPhysical: 0), "4GiB not offered for 7GiB+")
        check(ReaderGate.offered(physical: 8 << 30, minPhysical: 7 << 30, maxPhysical: 0), "8GiB offered for 7GiB+")
        print(fails == 0 ? "prime6-review: all passed" : "prime6-review: \(fails) failed")
        exit(fails == 0 ? 0 : 1)
    }
}
