#include "swarm.h"

#ifdef __ANDROID__
#include <android/multinetwork.h>
#endif
#include <arpa/inet.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <unistd.h>

#include <cerrno>
#include <chrono>

namespace duo {

static int64_t millis() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

static uint32_t read32(const uint8_t* src) {
    uint32_t n;
    std::memcpy(&n, src, 4);
    return ntohl(n);
}

static void append32(Bytes& dst, uint32_t n) {
    auto offset = dst.size();
    dst.resize(offset + 4);
    n = htonl(n);
    std::memcpy(dst.data() + offset, &n, 4);
}

static int connectPeer(uint64_t network, const Endpoint& target) {
    sockaddr_in v4{};
    sockaddr_in6 v6{};
    std::memcpy(&v6.sin6_addr, target.data(), 16);
    std::memcpy(&v6.sin6_port, target.data() + 16, 2);
    v6.sin6_family = AF_INET6;
    auto* address = reinterpret_cast<sockaddr*>(&v6);
    socklen_t length = sizeof(v6);
    if (IN6_IS_ADDR_V4MAPPED(&v6.sin6_addr)) {
        v4.sin_family = AF_INET;
        std::memcpy(&v4.sin_addr, target.data() + 12, 4);
        v4.sin_port = v6.sin6_port;
        address = reinterpret_cast<sockaddr*>(&v4);
        length = sizeof(v4);
    }
    int fd = socket(address->sa_family, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
#ifdef __ANDROID__
    if (!network || android_setsocknetwork(network, fd) != 0) {
        close(fd);
        return -1;
    }
#else
    (void)network;
#endif
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    if (connect(fd, address, length) == 0 || errno == EINPROGRESS) return fd;
    close(fd);
    return -1;
}

struct Peer {
    const int fd, lane, id;
    const Endpoint address;
    int64_t lastData;
    int64_t idleSince = 0;
    int64_t retryPick = 0;
    bool handshake = false;
    bool allowPex = false;
    int64_t lastPex = 0;
    bool choked = true;
    Bytes input, output, bits;
    std::vector<Request> pending;
    unsigned window;
    size_t sent = 0;

    Peer(int fd, int lane, int id, const Endpoint& address, int64_t now, const Bytes& hello,
         size_t count) : fd(fd), lane(lane), id(id), address(address), lastData(now),
                         output(hello), bits((count + 7) / 8), window(lane == 1 ? 3 : 6) {}
    ~Peer() { close(fd); }

    bool message(View msg, Picker& picker, Lane& stats, int64_t now) {
        if (msg.empty()) return true;
        switch (msg[0]) {
        case 0:
            choked = true;
            // Close before handing outstanding requests to another peer.
            return pending.empty();
        case 1:
            choked = false;
            return true;
        case 4: {
            if (msg.size() != 5) return false;
            auto i = read32(msg.data() + 1);
            if (i >= picker.count()) return false;
            bits[i / 8] |= 0x80 >> (i % 8);
            return true;
        }
        case 5:
            if (msg.size() != bits.size() + 1) return false;
            std::copy(msg.begin() + 1, msg.end(), bits.begin());
            return true;
        case 20:
            if (allowPex && msg.size() > 2 && msg[1] == 1 && msg.size() < 8192 &&
                stats.pex.size() < 12 && (!lastPex || now - lastPex >= 55000)) {
                stats.pex.emplace_back(msg.begin() + 2, msg.end());
                lastPex = now;
            }
            return true;
        case 7: {
            if (msg.size() < 10 || msg.size() > 9 + blockSize) return false;
            auto index = read32(msg.data() + 1);
            auto offset = read32(msg.data() + 5);
            auto r = std::find_if(pending.begin(), pending.end(), [=](const auto& req) {
                return req.index == index && req.offset == offset;
            });
            if (r == pending.end() || !picker.accept(id, *r, msg.subspan(9))) return false;
            stats.bytes += r->length;
            // Grow the pipeline only on peers that drain it quickly.
            auto latency = now - r->since;
            if (latency < 450 && window < 96) ++window;
            if (latency > 1600 && window > 2) window = std::max(2u, window * 3 / 4);
            pending.erase(r);
            lastData = now;
            return true;
        }
        default:
            return true;
        }
    }

    bool receive(const Bytes& hello, Picker& picker, Lane& stats, int64_t now) {
        uint8_t buffer[65536];
        auto n = recv(fd, buffer, sizeof(buffer), 0);
        if (n <= 0) return n < 0 && (errno == EAGAIN || errno == EINTR);
        input.insert(input.end(), buffer, buffer + n);
        size_t used = 0;
        if (!handshake) {
            if (input.size() < 68) return true;
            if (std::memcmp(input.data(), hello.data(), 20) != 0 ||
                std::memcmp(input.data() + 28, hello.data() + 28, 20) != 0 ||
                std::memcmp(input.data() + 48, hello.data() + 48, 20) == 0) return false;
            handshake = true;
            ++stats.handshakes;
            used = 68;
            allowPex = (input[25] & hello[25] & 0x10) != 0;
            if (allowPex) {
                constexpr char capabilities[] = "d1:md6:ut_pexi1eee";
                append32(output, sizeof(capabilities) - 1 + 2);
                output.insert(output.end(), {20, 0});
                output.insert(output.end(), capabilities, capabilities + sizeof(capabilities) - 1);
            }
            output.insert(output.end(), {0, 0, 0, 1, 2}); // interested
            lastData = now;
        }
        while (used + 4 <= input.size()) {
            auto len = read32(input.data() + used);
            if (len > std::max<size_t>(bits.size() + 1, 65536)) return false;
            if (used + 4 + len > input.size()) {
                // Only credit actual payload for a block still owned by this peer.
                const auto* msg = input.data() + used + 4;
                if (input.size() - used > 13 && msg[0] == 7) {
                    const auto index = read32(msg + 1);
                    const auto offset = read32(msg + 5);
                    if (std::none_of(pending.begin(), pending.end(), [=](const auto& req) {
                        return req.index == index && req.offset == offset && req.length + 9 == len;
                    })) return false;
                    lastData = now;
                }
                break;
            }
            if (!message(View(input).subspan(used + 4, len), picker, stats, now)) return false;
            used += len + 4;
        }
        input.erase(input.begin(), input.begin() + used);
        return true;
    }

    bool fill(Picker& picker, Lane& stats, int64_t now) {
        if (!handshake) return now - lastData < 5500;
        if (choked) return now - lastData < 18000;
        if (!pending.empty()) {
            // A large pipeline can outlive a sudden drop in link speed. Keep useful
            // replies flowing, but do not let an omitted block stall the final piece.
            const auto age = now - pending.front().since;
            if (expired(age, now - lastData)) {
                ++stats.timeouts;
                return false;
            }
        }
        if (!output.empty() || now < retryPick) return true;
        while (pending.size() < window) {
            auto r = picker.pick(id, bits, now, lane == 1);
            if (!r) {
                retryPick = now + 75;
                break;
            }
            idleSince = 0;
            pending.push_back(*r);
            append32(output, 13);
            output.push_back(6);
            append32(output, r->index);
            append32(output, r->offset);
            append32(output, r->length);
        }
        if (pending.empty() && !idleSince) idleSince = now;
        return !idleSince || now - idleSince < 20000;
    }

    bool sendQueued() {
        if (output.empty()) return true;
        auto n = send(fd, output.data() + sent, output.size() - sent, MSG_NOSIGNAL);
        if (n <= 0) return n < 0 && (errno == EAGAIN || errno == EINTR);
        sent += n;
        if (sent == output.size()) {
            sent = 0;
            output.clear();
        }
        return true;
    }
};

Swarm::Swarm(uint64_t length, int stride, Bytes resume, uint64_t budget, View hash, View ids,
             int maxPeers, bool exchange, uint64_t cellBudget)
    : dialLimit(std::clamp(maxPeers, 1, 64)),
      picker(length, stride, std::move(resume), budget, cellBudget) {
    for (int i = 0; i < 2; ++i) {
        const char protocol[] = "\x13" "BitTorrent protocol";
        auto& h = hello[i];
        h.assign(protocol, protocol + 20);
        h.resize(28);
        if (exchange) h[25] = 0x10;
        h.insert(h.end(), hash.begin(), hash.end());
        auto id = ids.subspan(20 * i, 20);
        h.insert(h.end(), id.begin(), id.end());
    }
}

Swarm::~Swarm() = default;

bool Swarm::cellDrained() const {
    return web.empty() && picker.cellCapped() && std::none_of(peers.begin(), peers.end(), [](const auto& peer) {
        return peer->lane == 1 && !peer->pending.empty();
    });
}

bool Swarm::webBlock(View bytes) {
    if (web.empty() || !picker.accept(-2, web.front(), bytes)) return false;
    lanes[1].bytes += bytes.size();
    web.pop_front();
    return true;
}

void Swarm::cancelWeb() {
    // release() resets the picker cursor when the last owner leaves a piece.
    for (auto r = web.rbegin(); r != web.rend(); ++r) picker.release(-2, *r);
    web.clear();
}

void Swarm::dial(int lane, int64_t now) {
    if (lane == 1 && picker.cellCapped()) return;
    auto& l = lanes[lane];
    if (!l.network || pool.empty() || l.nextDial > now || picker.capped) return;
    auto count = std::count_if(peers.begin(), peers.end(),
                               [lane](const auto& peer) { return peer->lane == lane; });
    size_t tried = 0;
    int burst = 0;
    for (; count < dialLimit && burst < 6 && tried < pool.size(); ++tried) {
        const auto& address = pool[l.cursor++ % pool.size()];
        if (l.cooldown[address] > now) continue;
        if (std::any_of(peers.begin(), peers.end(), [&](const auto& peer) {
            return peer->lane == lane && peer->address == address;
        })) continue;
        l.cooldown[address] = now + 25000;
        ++l.attempts;
        ++burst;
        int fd = connectPeer(l.network, address);
        if (fd < 0) continue;
        peers.emplace_back(std::make_unique<Peer>(fd, lane, ++serial, address, now,
                                                  hello[lane], picker.count()));
        ++count;
    }
    l.nextDial = now + (burst && tried >= pool.size() ? 2000 : 250);
}

void Swarm::drop(size_t i) {
    auto& p = *peers[i];
    if (p.handshake) lanes[p.lane].cooldown[p.address] = millis() + 5000;
    for (const auto& r : peers[i]->pending) picker.release(peers[i]->id, r);
    peers.erase(peers.begin() + i);
}

void Swarm::pollPeers() {
    std::array<pollfd, 128> fds;
    size_t count = 0;
    for (auto& p : peers) {
        short events = POLLIN;
        if (!p->output.empty()) events |= POLLOUT;
        fds[count++] = {p->fd, events, 0};
    }
    if (poll(fds.data(), count, 35) < 0) return;
    auto now = millis();
    for (size_t i = peers.size(); i-- > 0;) {
        auto& p = *peers[i];
        auto flags = fds[i].revents;
        if (flags & POLLIN) {
            if (!p.receive(hello[p.lane], picker, lanes[p.lane], now)) {
                drop(i);
                continue;
            }
            // Drain the kernel's receive buffer before releasing any pending blocks.
            if (flags & (POLLERR | POLLHUP)) continue;
        }
        if ((flags & (POLLERR | POLLNVAL | POLLHUP)) ||
            !p.fill(picker, lanes[p.lane], now) ||
            (((flags & POLLOUT) || p.handshake) && !p.sendQueued())) {
            drop(i);
        }
    }
}

void Swarm::step(uint64_t wifi, uint64_t cell, View endpoints) {
    for (size_t i = 0; i + 18 <= endpoints.size() && pool.size() < 2048; i += 18) {
        Endpoint ep;
        std::copy_n(endpoints.data() + i, 18, ep.begin());
        if (std::find(pool.begin(), pool.end(), ep) == pool.end()) pool.push_back(ep);
    }
    uint64_t networks[] = {wifi, cell};
    for (int l = 0; l < 2; ++l) {
        if (lanes[l].network != networks[l]) {
            for (size_t i = peers.size(); i-- > 0;) {
                if (peers[i]->lane == l) drop(i);
            }
            lanes[l].cooldown.clear();
            lanes[l].network = networks[l];
            lanes[l].nextDial = 0;
        }
    }
    int64_t until = millis() + 95;
    while (!picker.hasPiece() && !picker.exhausted() && millis() < until) {
        auto now = millis();
        dial(0, now);
        dial(1, now);
        pollPeers();
    }
    for (auto& lane : lanes) lane.connected = 0;
    for (auto& p : peers) lanes[p->lane].connected += p->handshake;
}
}
