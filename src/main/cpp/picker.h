#pragma once

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <deque>
#include <map>
#include <optional>
#include <span>
#include <vector>

namespace duo {

using Bytes = std::vector<uint8_t>;
using View = std::span<const uint8_t>;
constexpr uint32_t blockSize = 16384;

struct Request {
    uint32_t index, offset, length;
    int64_t since;
};

// A single event loop owns this table for both networks. The writer only borrows
// complete, immutable buffers until finish() is called back on the event loop.
class Picker {
    enum State : uint8_t { missing, active, verified };
    static constexpr int received = -1;
    struct Piece {
        explicit Piece(size_t length) : data(length), owner((length + blockSize - 1) / blockSize) {}
        Bytes data;
        std::vector<int> owner;
        size_t filled = 0;
        size_t next = 0;
    };

    const uint64_t size;
    const uint32_t stride;
    const uint64_t budget;
    const uint64_t cellBudget;
    uint64_t cellRequested = 0;
    Bytes state;
    std::map<uint32_t, Piece> live;
    std::deque<uint32_t> ready;
    size_t cursor = 0;
    size_t inFlight = 0;

    std::optional<Request> reserve(uint32_t index, Piece& p, int peer, int64_t now, bool cell) {
        auto slot = std::find(p.owner.begin() + p.next, p.owner.end(), 0);
        if (slot == p.owner.end()) return {};
        auto offset = static_cast<uint32_t>(slot - p.owner.begin()) * blockSize;
        auto length = std::min<uint32_t>(blockSize, p.data.size() - offset);
        if (budget && requested + length > budget) {
            capped = true;
            return {};
        }
        *slot = peer;
        p.next = slot - p.owner.begin() + 1;
        if (cell) cellRequested += length;
        requested += length;
        ++inFlight;
        return Request{index, offset, length, now};
    }

public:
    uint64_t requested = 0;
    uint64_t released = 0;
    bool capped = false;

    Picker(uint64_t size, uint32_t stride, Bytes resume, uint64_t budget, uint64_t cellBudget = 0)
        : size(size), stride(stride), budget(budget), cellBudget(cellBudget), state(std::move(resume)) {
        for (auto& s : state) s = s ? verified : missing;
    }

    uint64_t mobileRequests() const { return cellRequested; }
    size_t count() const { return state.size(); }
    bool cellCapped() const {
        return cellBudget && cellRequested + std::min(stride, blockSize) > cellBudget;
    }
    bool exhausted() const { return capped && !inFlight && ready.empty(); }

    // HTTPS consumes the same credits and slots as a cellular peer. Stop at
    // the first hole, in-flight Wi-Fi block, checkpoint or piece boundary gap.
    std::deque<Request> reserveRange(uint32_t limit) {
        std::deque<Request> result;
        if (stride % blockSize || limit < blockSize || capped || cellCapped()) return result;
        Bytes all((count() + 7) / 8, 0xff);
        auto first = pick(-2, all, 0, true);
        if (!first) return result;
        result.push_back(*first);
        uint64_t position = uint64_t(first->index) * stride + first->offset + first->length;
        uint32_t length = first->length;
        while (position < size && length + blockSize <= limit && !cellCapped()) {
            uint32_t index = position / stride;
            auto offset = position % stride;
            if (state[index] == verified) break;
            if (state[index] == missing) {
                if (offset || live.size() >= 128 || (live.size() + 1) * stride > 48u * 1024 * 1024) break;
                state[index] = active;
                live.try_emplace(index, std::min<uint64_t>(stride, size - position));
            }
            auto& piece = live.at(index);
            if (piece.next != offset / blockSize || piece.owner[piece.next] != 0) break;
            auto next = reserve(index, piece, -2, 0, true);
            if (!next) break;
            result.push_back(*next);
            position += next->length;
            length += next->length;
        }
        return result;
    }

    uint64_t absolute(const Request& r) const { return uint64_t(r.index) * stride + r.offset; }

    std::optional<Request> pick(int peer, View bits, int64_t now, bool cell = false) {
        auto has = [&](size_t i) { return bits[i / 8] & (0x80 >> (i % 8)); };
        if (capped || (cell && cellCapped())) return {};
        for (auto& [i, p] : live) {
            if (!has(i)) continue;
            if (auto request = reserve(i, p, peer, now, cell)) return request;
            if (capped) return {};
        }
        if (live.size() >= 128 || (live.size() + 1) * stride > 48u * 1024 * 1024) return {};
        for (size_t n = count(); n; --n) {
            auto i = cursor;
            cursor = (cursor + 1) % count();
            if (state[i] != missing || !has(i)) continue;
            auto length = std::min<uint64_t>(stride, size - i * uint64_t(stride));
            state[i] = active;
            return reserve(i, live.try_emplace(i, length).first->second, peer, now, cell);
        }
        return {};
    }

    void release(int peer, const Request& r) {
        auto it = live.find(r.index);
        if (it == live.end()) return;
        auto& owner = it->second.owner[r.offset / blockSize];
        if (owner == peer) {
            owner = 0;
            auto& p = it->second;
            p.next = std::min<size_t>(p.next, r.offset / blockSize);
            if (!p.filled && std::all_of(p.owner.begin(), p.owner.end(), [](int id) { return !id; })) {
                state[r.index] = missing;
                cursor = r.index;
                live.erase(it);
            }
            --inFlight;
            ++released;
        }
    }

    bool accept(int peer, const Request& r, View data) {
        auto it = live.find(r.index);
        if (it == live.end() || data.size() != r.length) return false;
        auto& p = it->second;
        auto& owner = p.owner[r.offset / blockSize];
        if (owner != peer) return false;
        std::memcpy(p.data.data() + r.offset, data.data(), data.size());
        owner = received;
        --inFlight;
        p.filled += data.size();
        if (p.filled == p.data.size()) ready.push_back(r.index);
        return true;
    }

    template<class Write>
    bool forEachPartial(Write write) const {
        for (auto& [index, p] : live) {
            for (size_t j = 0; j < p.owner.size(); ++j) {
                if (p.owner[j] != received) continue;
                size_t offset = j * blockSize;
                auto bytes = View(p.data).subspan(offset, std::min<size_t>(blockSize, p.data.size() - offset));
                if (!write(index, offset, bytes)) return false;
            }
        }
        return true;
    }

    void restore(uint32_t index, uint32_t offset, View bytes) {
        if (index >= count() || state[index] == verified || offset % blockSize) return;
        auto length = std::min<uint64_t>(stride, size - uint64_t(index) * stride);
        if (offset >= length || bytes.size() != std::min<uint64_t>(blockSize, length - offset)) return;
        if (state[index] == missing) {
            if (live.size() >= 128 || (live.size() + 1) * stride > 48u * 1024 * 1024) return;
            live.try_emplace(index, length);
            state[index] = active;
        }
        auto& p = live.at(index);
        auto& slot = p.owner[offset / blockSize];
        if (slot != 0) return;
        slot = received;
        std::memcpy(p.data.data() + offset, bytes.data(), bytes.size());
        p.filled += bytes.size();
        if (p.filled == p.data.size()) ready.push_back(index);
    }

    bool hasPiece() const { return !ready.empty(); }

    int take() {
        if (ready.empty()) return -1;
        auto index = ready.front();
        ready.pop_front();
        return static_cast<int>(index);
    }

    Bytes& data(int index) { return live.at(index).data; }

    void finish(uint32_t index, bool valid) {
        live.erase(index);
        state[index] = valid ? verified : missing;
        if (!valid) cursor = index;
    }
};
}
