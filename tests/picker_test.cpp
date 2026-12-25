#include "checkpoint.h"
#include "swarm.h"

#include <cassert>
#include <set>
#include <tuple>

using namespace duo;

int main() {
    static_assert(!expired(8500, 8500));
    static_assert(expired(9000, 7000));
    static_assert(!expired(32000, 1000));
    static_assert(expired(45001, 100));
    Bytes all{0xff};
    Picker p(2 * blockSize + 391, 2 * blockSize, Bytes(2), 0);
    auto a = p.pick(1, all, 0).value();
    auto b = p.pick(2, all, 0).value();
    auto tail = p.pick(1, all, 1).value();
    assert(a.offset == 0 && b.offset == blockSize && tail.index == 1 && tail.length == 391);
    assert(!p.pick(2, all, 2));
    assert(!p.accept(2, a, Bytes(blockSize)));
    assert(!p.accept(1, a, Bytes(8)));
    p.release(1, a);
    auto again = p.pick(2, all, 3).value();
    assert(again.index == a.index && again.offset == a.offset);
    assert(!p.accept(1, a, Bytes(blockSize)));
    assert(p.accept(2, again, Bytes(blockSize, 7)));
    assert(!p.accept(2, again, Bytes(blockSize, 7)));
    assert(p.accept(1, tail, Bytes(391)));
    assert(p.take() == 1 && p.take() == -1);
    assert(!p.pick(1, all, 4));
    p.finish(1, false);
    assert(p.pick(1, all, 5)->index == 1);
    assert(p.released == 1);
    assert(!p.hasPiece());

    auto* out = tmpfile();
    assert(out && savePartial(p, fileno(out)));
    assert(lseek(fileno(out), 0, SEEK_SET) == 0);
    Picker resumed(2 * blockSize + 391, 2 * blockSize, Bytes{0, 1}, blockSize);
    readPartial(resumed, fileno(out));
    fclose(out);
    auto next = resumed.pick(2, all, 6).value();
    assert(next.offset == blockSize);
    assert(resumed.accept(2, next, Bytes(blockSize, 8)));
    assert(resumed.take() == 0);
    assert(resumed.data(0)[0] == 7 && resumed.data(0)[blockSize] == 8);
    resumed.finish(0, true);
    assert(!resumed.pick(1, all, 7));

    Picker cap(6 * blockSize, 2 * blockSize, Bytes(3), blockSize);
    auto held = cap.pick(3, Bytes{0x20}, 0).value();
    assert(held.index == 2);
    assert(!cap.pick(2, all, 1) && !cap.exhausted());
    cap.release(3, held);
    assert(cap.exhausted() && cap.requested == blockSize);

    Picker quota(4 * blockSize, 2 * blockSize, Bytes(2), 0, blockSize);
    auto mobile = quota.pick(1, all, 0, true).value();
    assert(quota.cellCapped() && !quota.pick(1, all, 1, true));
    quota.release(1, mobile);
    assert(!quota.pick(2, all, 1, true));
    auto wifi = quota.pick(3, all, 2).value();
    assert(wifi.index == mobile.index && wifi.offset == mobile.offset && !quota.capped);

    // HTTPS cannot skip holes, re-request restored data or compete with Wi-Fi.
    Picker web(8 * blockSize + 17, 4 * blockSize, Bytes(3), 0);
    web.restore(0, 2 * blockSize, Bytes(blockSize, 5));
    auto hold = web.pick(8, all, 0).value();
    auto shortRange = web.reserveRange(8 * blockSize);
    assert(shortRange.size() == 1 && web.absolute(shortRange[0]) == blockSize);
    assert(web.accept(-2, shortRange[0], Bytes(blockSize)));
    auto range = web.reserveRange(8 * blockSize);
    assert(range.size() == 6 && web.absolute(range[0]) == 3 * blockSize && range.back().length == 17);
    assert(!web.pick(1, all, 3));
    assert(web.accept(8, hold, Bytes(blockSize)));
    assert(web.accept(-2, range.front(), Bytes(blockSize)));
    assert(web.take() == 0 && web.data(0)[blockSize * 2] == 5);
    web.finish(0, true);
    for (size_t i = range.size(); i-- > 1;) web.release(-2, range[i]);
    assert(web.absolute(web.pick(1, all, 4).value()) == 4 * blockSize);
    Picker webQuota(8 * blockSize, 4 * blockSize, Bytes(2), 4 * blockSize, 3 * blockSize);
    assert(webQuota.reserveRange(8 * blockSize).size() == 3);
    assert(webQuota.cellCapped() && webQuota.reserveRange(8 * blockSize).empty());
    assert(webQuota.pick(1, all, 2) && !webQuota.pick(1, all, 3) && webQuota.capped);

    // Eight connections from two lanes, out-of-order ownership and a short final block.
    constexpr int pieces = 128;
    Picker many(1048576 * pieces - 1, 1048576, Bytes(pieces), 0);
    Bytes bits(pieces / 8, 0xff);
    std::set<std::pair<int, int>> seen;
    while (true) {
        std::vector<std::pair<int, Request>> batch;
        for (int i = 0; i < 100; ++i) {
            auto r = many.pick(1 + i % 8, bits, 0);
            if (!r) break;
            assert(seen.emplace(r->index, r->offset).second);
            batch.emplace_back(1 + i % 8, *r);
        }
        if (batch.empty()) break;
        std::reverse(batch.begin(), batch.end());
        for (auto& [peer, r] : batch) assert(many.accept(peer, r, Bytes(r.length)));
        while (many.hasPiece()) many.finish(many.take(), true);
    }
    assert(seen.size() == pieces * 64);
    assert(many.requested == 1048576 * pieces - 1 && many.released == 0);
    puts("picker: OK, 8192 unique requests, recovery, caps, integrity, partial restart");
}
