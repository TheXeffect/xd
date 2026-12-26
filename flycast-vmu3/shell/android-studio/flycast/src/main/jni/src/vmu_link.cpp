// XD VMU-3 Fix 12 (vc27): VMU link transport — see vmu_link.h for the
// design. The protocol state machine below is a close port of the
// milestone-2 spike harness (vmu-link-spike/sockharness.c), which
// passed all four of its phases over a real TCP socket; the only
// structural change is the one the integration checklist prescribes:
// the socket pump moved to its own thread behind byte queues, while
// the shadow puppeteering + protocol stayed on the emulator's frame
// loop. One deliberate deviation from the harness: the cable is
// attached only AFTER the peer's HELLO has been validated (version +
// opposite role), not as soon as our own HELLO is queued — P7.3 must
// not rise for a mispairing or a version mismatch.
//
// XD VMU-3 Fix 15 (vc30): session-end semantics. Xue's live test of
// vc28 + XVMU connected and ran a Chao Adventure exchange, then the
// link flapped Connected/Lost at frame rate and froze, and stale
// sessions ("link already active", the peer never unplugging) needed
// Play VMU fully closed and reopened. Root causes, all in this file:
// (1) XD_LINK_DOWN was not terminal in xdLinkEmuSlice — the frame
// after a socket death detached the cable, the still-validated HELLO
// re-attached it the next frame, the still-dead socket detached it
// again, forever. DOWN (like ERROR) now ends the session exactly
// once, and a dead socket voids the HELLO before any attach.
// (2) failSession left the transport up: the peer never saw the
// failure and sat "Connected" on a half-open socket while this side
// refused a new session. failSession and xdLinkStop now shutdown()
// the data fd (tracked as g_activeFd) so an end on either side is an
// immediate, clean close on both. (3) xdLinkStop now also resets the
// whole protocol state (Link struct, HELLO counter, wire queues), so
// Unplug provably leaves nothing behind. The wire protocol, HELLO
// semantics and the credit rule are unchanged — nothing here can drop
// a session for a stall; only the socket thread reporting a real
// socket death (EOF / send / recv / poll error) ends one.

#include "vmu_link.h"

#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstring>
#include <deque>
#include <mutex>
#include <thread>

#include <fcntl.h>
#include <poll.h>
#include <unistd.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/socket.h>
#include <sys/types.h>

#include <gimbal/core/gimbal_result.h>
#include "evmu/hw/evmu_ram.h"
#include "evmu/hw/evmu_sio.h"
#include "evmu/types/evmu_ibehavior.h"
#include "evmu/fs/evmu_file_manager.h"

// Private engine entry point (libevmu/lib/source/hw/evmu_sio_.h);
// advances ONLY a device's Sio peripheral. Used for the shadow, whose
// CPU never runs.
extern "C" void EvmuSio__advance(EvmuSio *pSelf, unsigned cycles);

#ifdef __ANDROID__
#include <android/log.h>
#define LINK_LOG(...) __android_log_print(ANDROID_LOG_INFO, "XD-VMU3", __VA_ARGS__)
#else
#include <cstdio>
#define LINK_LOG(...) do { fprintf(stderr, "XD-VMU3 link: "); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

namespace {

// SFR addresses / bits, same values the spike harness used.
constexpr unsigned ADDR_SCON0 = 0x130;
constexpr unsigned ADDR_SBUF0 = 0x131;
constexpr unsigned ADDR_SCON1 = 0x134;
constexpr unsigned ADDR_SBUF1 = 0x135;
constexpr uint8_t SCON_CTRL = 0x08;
constexpr uint8_t SCON_END = 0x02;

constexpr uint8_t WIRE_HELLO = 'H';
constexpr uint8_t WIRE_CREDIT = 'C';
constexpr uint8_t WIRE_DATA = 'D';
constexpr uint8_t LINK_PROTOCOL_VERSION = 1;
constexpr unsigned SHADOW_CHUNK_CYCLES = 6000;	// ~1 ms of 6 MHz CPU time
constexpr int HELLO_TIMEOUT_FRAMES = 60 * 15;	// ~15 s at the 60 Hz frame loop

enum Mode { MODE_NONE, MODE_WIFI, MODE_LOCAL };

uint8_t sfrRd(EvmuDevice *dev, unsigned addr)
{
	return EvmuRam_readData(dev->pRam, (EvmuAddress)addr);
}
void sfrWr(EvmuDevice *dev, unsigned addr, uint8_t v)
{
	EvmuRam_writeData(dev->pRam, (EvmuAddress)addr, v);
}

// ---- session state -------------------------------------------------
Mode g_mode = MODE_NONE;
std::atomic<int> g_state{XD_LINK_IDLE};
std::mutex g_statusMutex;
std::string g_status = "Not linked";
EvmuDevice *g_main = nullptr;
EvmuDevice *g_shadow = nullptr;		// Wi-Fi mode
EvmuDevice *g_second = nullptr;		// local mode
std::string g_secondPath;
char g_role = '?';
bool g_attached = false;

void setStatus(const std::string& text)
{
	std::lock_guard<std::mutex> lock(g_statusMutex);
	g_status = text;
}
void setState(int state, const std::string& status)
{
	g_state.store(state);
	setStatus(status);
}

// ---- wire queues (socket thread <-> protocol) ----------------------
std::mutex g_wireMutex;
std::deque<uint8_t> g_wireIn;		// socket -> protocol
std::deque<uint8_t> g_wireOut;		// protocol -> socket
std::atomic<bool> g_sockDown{false};
std::atomic<bool> g_stopFlag{false};
std::thread g_sockThread;
int g_listenFd = -1;			// host mode, so stop can break the accept wait
int g_activeFd = -1;			// Fix 15: the accepted/connected data fd,
					// tracked like g_listenFd so the failure and
					// stop paths can shutdown() it — the peer then
					// sees the close at once instead of sitting on
					// a half-open socket until its next send fails

void wireOutPush(const uint8_t *p, size_t n)
{
	std::lock_guard<std::mutex> lock(g_wireMutex);
	for (size_t i = 0; i < n; i++)
		g_wireOut.push_back(p[i]);
}

// ---- protocol state (protocol-thread only: start/stop/emu slice) ---
struct Link {
	int inState = 0;	// 0=tag, 1=hello version, 2=hello role, 3=data payload
	bool helloSent = false;
	bool helloSeen = false;
	bool helloOk = false;
	char peerRole = '?';
	unsigned creditsIn = 0;
	unsigned creditsGranted = 0;
	unsigned bytesToPeer = 0;
	unsigned dataFromPeer = 0;
	uint8_t inq[1024];
	unsigned inqHead = 0, inqCount = 0;
	int shadowArmed = 0;
	int shadowTxBusy = 0;
	unsigned delivered = 0;
	std::deque<uint8_t> out;	// protocol outbox, flushed to g_wireOut per chunk
};
Link L;
int g_helloWaitFrames = 0;

void protoQueue(const uint8_t *p, size_t n)
{
	for (size_t i = 0; i < n; i++)
		L.out.push_back(p[i]);
}
void protoQueueCredit()
{
	uint8_t b = WIRE_CREDIT;
	protoQueue(&b, 1);
	L.creditsGranted++;
}
void protoQueueData(uint8_t v)
{
	uint8_t b[2] = { WIRE_DATA, v };
	protoQueue(b, 2);
	L.bytesToPeer++;
}
void protoFlush()
{
	if (L.out.empty())
		return;
	std::lock_guard<std::mutex> lock(g_wireMutex);
	for (uint8_t b : L.out)
		g_wireOut.push_back(b);
	L.out.clear();
}

// Fix 15: tear the transport down WITHOUT joining the socket thread
// (failSession runs on the frame loop; xdLinkStop joins later). The
// stop flag ends the pump/accept loops, and shutdown() on both fds
// makes the peer's pump see the close immediately — before this, a
// failed session left the socket open, so the peer stayed "Connected"
// on a dead session and this side refused a new Host/Join with
// "already active" until Play VMU was closed and reopened.
void killTransport()
{
	g_stopFlag.store(true);
	if (g_listenFd >= 0)
		shutdown(g_listenFd, SHUT_RDWR);
	if (g_activeFd >= 0)
		shutdown(g_activeFd, SHUT_RDWR);
}

void failSession(const std::string& why)
{
	if (g_attached && g_main != nullptr) {
		EvmuSio_detachLink(g_main);
		g_attached = false;
	}
	// The session is dead: a validated HELLO must never re-attach
	// the cable after a failure (see the DOWN handling in
	// xdLinkEmuSlice — that re-attach was the on-device flap).
	L.helloOk = false;
	if (g_mode == MODE_WIFI)
		killTransport();
	LINK_LOG("link error: %s", why.c_str());
	setState(XD_LINK_ERROR, why);
}

// Feed one received wire byte into the protocol state machine.
void linkFeed(uint8_t b)
{
	switch (L.inState) {
	case 0:
		if (b == WIRE_CREDIT)
			L.creditsIn++;
		else if (b == WIRE_DATA)
			L.inState = 3;
		else if (b == WIRE_HELLO)
			L.inState = 1;
		else
			failSession("Link error: bad data from the other XD — unplugged");
		break;
	case 1:	// HELLO version byte
		if (b != LINK_PROTOCOL_VERSION) {
			failSession("Link error: the other XD runs a different link version — unplugged");
			L.inState = 0;
		} else {
			L.inState = 2;
		}
		break;
	case 2:	// HELLO role byte
		L.peerRole = (char)b;
		L.inState = 0;
		L.helloSeen = true;
		if (b == g_role) {
			failSession("Link error: both sides tried the same role — one must host, one must join");
		} else {
			L.helloOk = true;
		}
		break;
	case 3:	// DATA payload
		L.inState = 0;
		if (L.inqCount >= sizeof(L.inq)) {
			failSession("Link error: receive buffer overflow — unplugged");
			break;
		}
		L.inq[(L.inqHead + L.inqCount) % sizeof(L.inq)] = b;
		L.inqCount++;
		L.dataFromPeer++;
		break;
	}
}

// ---- socket thread ---------------------------------------------------
// Raw byte mover only: session setup (listen/accept or connect), then
// pump between the fd and the wire queues. Never touches a device or
// protocol state. poll() timeouts only idle-wait / watch the stop
// flag; correctness never depends on them.

void pumpLoop(int fd)
{
	uint8_t buf[4096];
	while (!g_stopFlag.load()) {
		// Gather what the protocol wants sent.
		uint8_t outBuf[4096];
		size_t outLen = 0;
		{
			std::lock_guard<std::mutex> lock(g_wireMutex);
			while (!g_wireOut.empty() && outLen < sizeof(outBuf)) {
				outBuf[outLen++] = g_wireOut.front();
				g_wireOut.pop_front();
			}
		}
		struct pollfd pfd;
		pfd.fd = fd;
		pfd.events = POLLIN | (outLen ? POLLOUT : 0);
		pfd.revents = 0;
		int pr = poll(&pfd, 1, 20);
		if (pr < 0) {
			if (errno == EINTR)
				continue;
			break;
		}
		if (pfd.revents & POLLOUT) {
			ssize_t n = send(fd, outBuf, outLen, MSG_NOSIGNAL);
			if (n > 0) {
				if ((size_t)n < outLen) {
					// Partial send: put the rest back at the front.
					std::lock_guard<std::mutex> lock(g_wireMutex);
					for (size_t i = outLen; i-- > (size_t)n;)
						g_wireOut.push_front(outBuf[i]);
				}
			} else if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK) {
				break;
			} else {
				std::lock_guard<std::mutex> lock(g_wireMutex);
				for (size_t i = outLen; i-- > 0;)
					g_wireOut.push_front(outBuf[i]);
			}
		}
		if (pfd.revents & (POLLIN | POLLHUP | POLLERR)) {
			ssize_t n = recv(fd, buf, sizeof(buf), 0);
			if (n == 0)
				break;	// peer closed
			if (n < 0) {
				if (errno != EAGAIN && errno != EWOULDBLOCK)
					break;
			} else {
				std::lock_guard<std::mutex> lock(g_wireMutex);
				for (ssize_t i = 0; i < n; i++)
					g_wireIn.push_back(buf[i]);
			}
		}
		if (pfd.revents & (POLLHUP | POLLERR))
			break;
	}
	g_sockDown.store(true);
}

void socketThreadMain(bool host, std::string ip)
{
	int fd = -1;
	if (host) {
		int ls = socket(AF_INET, SOCK_STREAM, 0);
		if (ls < 0) { g_sockDown.store(true); return; }
		int one = 1;
		setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
		struct sockaddr_in a;
		memset(&a, 0, sizeof(a));
		a.sin_family = AF_INET;
		a.sin_addr.s_addr = htonl(INADDR_ANY);
		a.sin_port = htons(XD_LINK_PORT);
		if (bind(ls, (struct sockaddr *)&a, sizeof(a)) < 0 || listen(ls, 1) < 0) {
			close(ls);
			g_sockDown.store(true);
			return;
		}
		g_listenFd = ls;
		while (!g_stopFlag.load()) {
			struct pollfd pfd;
			pfd.fd = ls;
			pfd.events = POLLIN;
			pfd.revents = 0;
			if (poll(&pfd, 1, 100) > 0 && (pfd.revents & POLLIN)) {
				fd = accept(ls, nullptr, nullptr);
				break;
			}
		}
		close(ls);
		g_listenFd = -1;
		if (fd < 0) { g_sockDown.store(true); return; }
	} else {
		// Session setup only: retry the connect for up to ~30 s
		// while the host side comes up. Not part of the protocol.
		for (int tries = 0; tries < 150 && !g_stopFlag.load(); tries++) {
			fd = socket(AF_INET, SOCK_STREAM, 0);
			if (fd < 0) break;
			struct sockaddr_in a;
			memset(&a, 0, sizeof(a));
			a.sin_family = AF_INET;
			a.sin_port = htons(XD_LINK_PORT);
			if (inet_pton(AF_INET, ip.c_str(), &a.sin_addr) == 1
					&& connect(fd, (struct sockaddr *)&a, sizeof(a)) == 0)
				break;
			close(fd);
			fd = -1;
			std::this_thread::sleep_for(std::chrono::milliseconds(200));
		}
		if (fd < 0) { g_sockDown.store(true); return; }
	}
	int one = 1;
	setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
	int fl = fcntl(fd, F_GETFL, 0);
	fcntl(fd, F_SETFL, fl | O_NONBLOCK);
	g_activeFd = fd;
	pumpLoop(fd);
	close(fd);
	g_activeFd = -1;
}

EvmuDevice *createDeviceFrom(const std::string& path, std::string& err)
{
	EvmuDevice *dev = EvmuDevice_create();
	if (dev == nullptr) {
		err = "out of memory";
		return nullptr;
	}
	EVMU_RESULT r = EvmuFileManager_load(dev->pFileMgr, path.c_str());
	if (!GBL_RESULT_SUCCESS(r)) {
		err = "VMU image failed to load";
		EvmuDevice_unref(dev);
		return nullptr;
	}
	EvmuIBehavior_reset(EVMU_IBEHAVIOR(dev));
	return dev;
}

} // namespace

bool xdLinkWifiStart(EvmuDevice *pMain, const std::string& imagePath,
		bool host, const std::string& ip, std::string& err)
{
	if (g_mode != MODE_NONE) {
		err = "A link is already active — unplug it first";
		return false;
	}
	if (pMain == nullptr) {
		err = "No Play VMU session — start Play VMU first";
		return false;
	}
	std::string loadErr;
	EvmuDevice *shadow = createDeviceFrom(imagePath, loadErr);
	if (shadow == nullptr) {
		err = "Link failed to start: " + loadErr;
		return false;
	}
	g_main = pMain;
	g_shadow = shadow;
	g_role = host ? 'A' : 'B';
	g_mode = MODE_WIFI;
	g_attached = false;
	L = Link();
	g_helloWaitFrames = 0;
	g_sockDown.store(false);
	g_stopFlag.store(false);
	{
		std::lock_guard<std::mutex> lock(g_wireMutex);
		g_wireIn.clear();
		g_wireOut.clear();
	}
	// Session hello goes out with the first pump.
	uint8_t hello[3] = { WIRE_HELLO, LINK_PROTOCOL_VERSION, (uint8_t)g_role };
	protoQueue(hello, 3);
	L.helloSent = true;
	protoFlush();
	g_sockThread = std::thread(socketThreadMain, host, ip);
	setState(host ? XD_LINK_WAITING : XD_LINK_CONNECTING,
			host ? "Hosting: waiting for the other XD to join…"
			     : "Joining: looking for the host XD…");
	LINK_LOG("wifi link start: host=%d ip=%s", (int)host, ip.c_str());
	return true;
}

bool xdLinkLocalStart(EvmuDevice *pMain, const std::string& image2Path,
		std::string& err)
{
	if (g_mode != MODE_NONE) {
		err = "A link is already active — unplug it first";
		return false;
	}
	if (pMain == nullptr) {
		err = "No Play VMU session — start Play VMU first";
		return false;
	}
	std::string loadErr;
	EvmuDevice *second = createDeviceFrom(image2Path, loadErr);
	if (second == nullptr) {
		err = "VMU 2 failed to start: " + loadErr;
		return false;
	}
	if (!EvmuSio_attachLink(pMain, second)) {
		EvmuDevice_unref(second);
		err = "Could not plug the two VMUs together";
		return false;
	}
	g_main = pMain;
	g_second = second;
	g_secondPath = image2Path;
	g_mode = MODE_LOCAL;
	g_attached = true;
	setState(XD_LINK_CONNECTED,
			"Linked on this device — VMU 2 is plugged in");
	LINK_LOG("local link start: second=%s", image2Path.c_str());
	return true;
}

void xdLinkEmuSlice(unsigned cycles)
{
	if (g_mode != MODE_WIFI || g_shadow == nullptr)
		return;
	int state = g_state.load();
	// Fix 15: DOWN is terminal too. Before this fix DOWN fell through
	// to the not-attached branch below, where the still-validated
	// HELLO re-attached the cable on the very next frame — then the
	// still-dead socket detached it again the frame after. The link
	// state (and P7.3) oscillated Connected/Lost at frame rate,
	// which is exactly the connected/lost flapping and the VMU
	// freeze Xue saw on device after a Chao exchange: the VMU
	// program watched its cable being yanked in and out 60 times a
	// second. A session now ends exactly once; only xdLinkStop
	// (Unplug) clears it, and only a fresh Host/Join starts anew.
	// Nothing in the live path treats a stall as link-down — the
	// credit protocol has no timeouts once attached — so a transient
	// stall can never reach this code; only the socket thread
	// reporting a real socket death (EOF / send / recv / poll error)
	// sets g_sockDown.
	if (state == XD_LINK_IDLE || state == XD_LINK_ERROR
			|| state == XD_LINK_DOWN)
		return;

	// Feed whatever the socket thread brought in.
	{
		std::deque<uint8_t> pending;
		{
			std::lock_guard<std::mutex> lock(g_wireMutex);
			pending.swap(g_wireIn);
		}
		for (uint8_t b : pending) {
			linkFeed(b);
			if (g_state.load() == XD_LINK_ERROR)
				break;
		}
	}
	if (g_state.load() == XD_LINK_ERROR) {
		protoFlush();
		return;
	}

	if (!g_attached) {
		// Fix 15: a dead socket is checked BEFORE the HELLO-attach,
		// and it voids the HELLO — the cable must never be plugged
		// in on a connection that is already gone.
		if (g_sockDown.load()) {
			L.helloOk = false;
			setState(XD_LINK_DOWN,
					"Link lost before it connected — unplug and try again");
			return;
		}
		if (L.helloOk) {
			if (EvmuSio_attachLink(g_main, g_shadow)) {
				g_attached = true;
				setState(XD_LINK_CONNECTED, "Connected — the VMUs are plugged in");
				LINK_LOG("wifi link connected: peer role %c", L.peerRole);
			} else {
				failSession("Link error: could not plug the cable in — unplugged");
			}
			return;
		}
		if (L.helloSent && ++g_helloWaitFrames > HELLO_TIMEOUT_FRAMES) {
			failSession("Link error: the other XD never answered — unplugged");
		}
		return;
	}

	// Attached: a dead socket drops P7.3 immediately, exactly like
	// the harness — the VMU program sees the unplug, and no partial
	// transfer is ever published by the receiving side's own logic.
	if (g_sockDown.load()) {
		EvmuSio_detachLink(g_main);
		g_attached = false;
		L.helloOk = false;	// Fix 15: never re-attach (see above)
		setState(XD_LINK_DOWN,
				"Link lost — if a game is stuck on the link screen, tap Reset VMU");
		LINK_LOG("wifi link down: data in=%u out=%u delivered=%u",
				L.dataFromPeer, L.bytesToPeer, L.delivered);
		return;
	}

	// Shadow management + advance, in ~1 ms chunks like the harness
	// slices, so byte pacing inside one frame stays fine-grained.
	unsigned remaining = cycles;
	do {
		unsigned chunk = remaining > SHADOW_CHUNK_CYCLES
				? SHADOW_CHUNK_CYCLES : remaining;
		remaining -= chunk;

		// RX hop: local SIO0 -> shadow SIO1, gated by credits.
		if (!L.shadowArmed && L.creditsIn > L.bytesToPeer) {
			uint8_t sc1 = sfrRd(g_shadow, ADDR_SCON1);
			if (!(sc1 & SCON_END) && !(sc1 & SCON_CTRL)) {
				sfrWr(g_shadow, ADDR_SCON1, (uint8_t)(sc1 | SCON_CTRL));
				L.shadowArmed = 1;
			}
		}
		// TX hop start: wire -> shadow SIO0 -> local SIO1.
		if (!L.shadowTxBusy && L.inqCount > 0) {
			uint8_t sc0 = sfrRd(g_shadow, ADDR_SCON0);
			if (!(sc0 & SCON_END) && !(sc0 & SCON_CTRL)) {
				uint8_t b = L.inq[L.inqHead];
				L.inqHead = (L.inqHead + 1) % sizeof(L.inq);
				L.inqCount--;
				sfrWr(g_shadow, ADDR_SBUF0, b);
				sfrWr(g_shadow, ADDR_SCON0, SCON_CTRL);	// LSB first
				L.shadowTxBusy = 1;
			}
		}

		EvmuSio__advance(g_shadow->pSio, chunk);

		// Harvest shadow SIO1: a byte from the local program is
		// complete -> put it on the wire.
		uint8_t sc1 = sfrRd(g_shadow, ADDR_SCON1);
		if (sc1 & SCON_END) {
			uint8_t b = sfrRd(g_shadow, ADDR_SBUF1);
			protoQueueData(b);
			L.shadowArmed = 0;
			sfrWr(g_shadow, ADDR_SCON1,
					(uint8_t)(sc1 & ~(SCON_END | SCON_CTRL)));
		}
		// Harvest shadow SIO0: a wire byte fully delivered into
		// the local SIO1.
		uint8_t sc0 = sfrRd(g_shadow, ADDR_SCON0);
		if (L.shadowTxBusy && (sc0 & SCON_END)) {
			L.delivered++;
			L.shadowTxBusy = 0;
			sfrWr(g_shadow, ADDR_SCON0, (uint8_t)(sc0 & ~SCON_END));
		}
		// Credit rule (verbatim from the harness): grant only
		// while the local receiver is armed and no earlier credit
		// is still in flight.
		uint8_t lsc1 = sfrRd(g_main, ADDR_SCON1);
		if ((lsc1 & SCON_CTRL) &&
				L.creditsGranted == L.delivered +
						(L.shadowTxBusy ? 1u : 0u) + L.inqCount) {
			protoQueueCredit();
		}
		protoFlush();
	} while (remaining > 0);
}

void xdLinkStop()
{
	if (g_mode == MODE_WIFI) {
		g_stopFlag.store(true);
		if (g_listenFd >= 0)
			shutdown(g_listenFd, SHUT_RDWR);
		// Fix 15: shutdown the data fd too — the peer's pump sees
		// the close immediately, so an Unplug here unplugs BOTH
		// ends (before, the peer only found out when its own next
		// send failed, and could sit "Connected" on a dead link).
		if (g_activeFd >= 0)
			shutdown(g_activeFd, SHUT_RDWR);
		if (g_sockThread.joinable())
			g_sockThread.join();
		g_listenFd = -1;
		g_activeFd = -1;
		if (g_attached && g_main != nullptr)
			EvmuSio_detachLink(g_main);
		g_attached = false;
		if (g_shadow != nullptr) {
			EvmuDevice_unref(g_shadow);
			g_shadow = nullptr;
		}
		// Fix 15: Unplug clears ALL protocol state, not just the
		// transport — no HELLO, credit, queue or counter residue
		// may leak into the next session.
		L = Link();
		g_helloWaitFrames = 0;
		{
			std::lock_guard<std::mutex> lock(g_wireMutex);
			g_wireIn.clear();
			g_wireOut.clear();
		}
	} else if (g_mode == MODE_LOCAL) {
		if (g_main != nullptr)
			EvmuSio_detachLink(g_main);
		g_attached = false;
		if (g_second != nullptr) {
			EvmuDevice_unref(g_second);
			g_second = nullptr;
		}
		g_secondPath.clear();
	}
	g_main = nullptr;
	g_mode = MODE_NONE;
	setState(XD_LINK_IDLE, "Not linked");
	LINK_LOG("link stopped");
}

void xdLinkAbortSocket()
{
	if (g_mode != MODE_WIFI)
		return;
	g_stopFlag.store(true);
	if (g_listenFd >= 0)
		shutdown(g_listenFd, SHUT_RDWR);
	if (g_activeFd >= 0)
		shutdown(g_activeFd, SHUT_RDWR);
	if (g_sockThread.joinable())
		g_sockThread.join();
	g_listenFd = -1;
	g_activeFd = -1;
	// Devices deliberately untouched: the caller quarantined them.
	g_attached = false;
	g_mode = MODE_NONE;
	setState(XD_LINK_ERROR, "Link stopped — restart XD before playing again");
}

int xdLinkState()
{
	return g_state.load();
}

bool xdLinkIsActive()
{
	return g_mode != MODE_NONE;
}

bool xdLinkIsLocal()
{
	return g_mode == MODE_LOCAL;
}

EvmuDevice *xdLinkSecondDevice()
{
	return g_mode == MODE_LOCAL ? g_second : nullptr;
}

const std::string& xdLinkSecondPath()
{
	return g_secondPath;
}

std::string xdLinkStatusText()
{
	std::lock_guard<std::mutex> lock(g_statusMutex);
	return g_status;
}

void xdLinkResetDevices(EvmuDevice *pMain)
{
	if (pMain != nullptr)
		EvmuIBehavior_reset(EVMU_IBEHAVIOR(pMain));
	if (g_mode == MODE_LOCAL && g_second != nullptr)
		EvmuIBehavior_reset(EVMU_IBEHAVIOR(g_second));
	LINK_LOG("link: VMU reset (mode=%d)", (int)g_mode);
}
