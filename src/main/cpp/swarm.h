#pragma once

#include "picker.h"

#include <array>
#include <memory>

namespace duo {

// Each address is IPv6 or IPv4-mapped IPv6, followed by a network-order port.
using Endpoint = std::array<uint8_t, 18>;

struct Peer;
struct Lane {
    uint64_t network = 0;
    uint64_t bytes = 0;
    size_t cursor = 0;
    int64_t nextDial = 0;
    int connected = 0;
    uint64_t attempts = 0;
    uint64_t handshakes = 0;
    uint64_t timeouts = 0;
    std::map<Endpoint, int64_t> cooldown;
    std::deque<Bytes> pex;
};

// An incomplete, matching block counts as activity. Other messages (including
// keep-alives) cannot extend this deadline. Bound the wait for an omitted offset.
constexpr bool expired(int64_t age, int64_t idle) {
    return age > 45000 || (age > 8500 && idle > 6500);
}

class Swarm {
    std::vector<std::unique_ptr<Peer>> peers;
    std::vector<Endpoint> pool;
    std::array<Bytes, 2> hello;
    int serial = 0;
    int dialLimit;
    void dial(int lane, int64_t now);
    void drop(size_t i);
    void pollPeers();

public:
    Picker picker;
    Lane lanes[2];
    std::deque<Request> web;
    bool webBlock(View bytes);
    void cancelWeb();
    Swarm(uint64_t length, int stride, Bytes resume, uint64_t budget, View hash, View ids, int maxPeers,
          bool exchange, uint64_t cellBudget);
    bool cellDrained() const;
    ~Swarm();
    void step(uint64_t wifi, uint64_t cell, View endpoints);
};
}
