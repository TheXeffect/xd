// XD VMU-3 Fix 12 (vc27): VMU-to-VMU link transport — Wi-Fi (TCP) and
// same-device local modes, built on the EvmuSio engine that the
// vmu-link-spike milestones proved (SPIKE_REPORT.md /
// SPIKE2_REPORT.md in ~/workspace/flycast-inspect/vmu-link-spike).
//
// Design (SPIKE2_REPORT.md integration checklist):
// - Wi-Fi mode: each XD instance attach-links its real session VMU to
//   a local "shadow" EvmuDevice that stands in for the remote VMU.
//   The shadow's CPU never runs; only its Sio peripheral advances,
//   from the emulator's frame loop (xdLinkEmuSlice, called by the
//   session thread under the core mutex). The wire protocol is the
//   spike's, verbatim: HELLO (now with a protocol version byte),
//   CREDIT (receiver-driven pacing — the hardware stall), DATA (one
//   completed SIO byte). At most one byte per direction is ever in
//   flight. P7.3 follows the socket exactly: the cable is attached
//   only after the HELLO exchange validates, and detached the moment
//   the socket dies, so a dropped link can never leave a partial
//   file behind (the receiver side only publishes at the end — that
//   property lives in the VMU-side programs/BIOS, the transport just
//   has to not invent bytes).
// - Local mode: the milestone-1 arrangement — the session VMU is
//   attach-linked directly to a second real EvmuDevice in the same
//   process (no shadow, no socket). The session thread steps both;
//   the UI switches which one is on screen / on the pad.
// - Threading: the socket lives on its own thread and only moves raw
//   bytes between the fd and two mutex-guarded queues. ALL protocol
//   state and ALL device/SFR access happens in xdLinkEmuSlice / the
//   start/stop calls, which the JNI layer only invokes while holding
//   the session core mutex (or while the session thread is stopped),
//   so the transport never races the emulator.
//
// This file is platform code (POSIX sockets); it has no JNI or
// Android dependencies beyond an optional log macro.

#ifndef XD_VMU_LINK_H
#define XD_VMU_LINK_H

#include <string>

#include "evmu/hw/evmu_device.h"

// Link states, mirrored in VmuPresentation (VMU_LINK_* constants).
enum XdLinkState {
	XD_LINK_IDLE = 0,		// no link session
	XD_LINK_WAITING = 1,		// hosting: listening, no peer yet
	XD_LINK_CONNECTING = 2,		// socket up or dialing, HELLO not settled
	XD_LINK_CONNECTED = 3,		// cable attached (P7.3 high on the VMU)
	XD_LINK_DOWN = 4,		// was connected (or nearly), socket died
	XD_LINK_ERROR = 5		// session failed (mispairing, bad version, ...)
};

constexpr int XD_LINK_PORT = 52100;	// mirrored in VmuPresentation for NSD

// Starts a Wi-Fi link session for the session VMU pMain (whose flash
// image lives at imagePath — the shadow loads the same image; its
// flash is never used). host=true listens on XD_LINK_PORT and claims
// role 'A'; host=false connects to ip:XD_LINK_PORT as role 'B'.
// Returns false with err set when the session cannot even start;
// pairing progress is reported through xdLinkState/xdLinkStatusText.
// Caller holds the session core mutex (or the session thread is
// stopped). Only one link session (Wi-Fi or local) at a time.
bool xdLinkWifiStart(EvmuDevice *pMain, const std::string& imagePath,
		bool host, const std::string& ip, std::string& err);

// Starts a same-device link: creates a second real VMU from
// image2Path, loads + resets it, and attach-links it to pMain.
// The second device is owned by the link layer until xdLinkStop();
// the session thread steps it via xdLinkSecondDevice().
bool xdLinkLocalStart(EvmuDevice *pMain, const std::string& image2Path,
		std::string& err);

// Wi-Fi only: advances the shadow/protocol state machine by the given
// number of emulated CPU cycles. Call once per session frame, under
// the core mutex, after stepping the main device. No-op otherwise.
void xdLinkEmuSlice(unsigned cycles);

// Ends any link session (Wi-Fi or local): detaches the cable, stops
// and joins the socket thread, and destroys the shadow / second
// device. Caller holds the core mutex (or the session thread is
// stopped). After this, xdLinkSecondDevice() is null again.
void xdLinkStop();

// Failure path for a wedged session thread: stops the socket thread
// and marks the session errored WITHOUT touching any device (the
// devices are quarantined by the caller, exactly like the session
// device itself). Devices are leaked, never freed.
void xdLinkAbortSocket();

int xdLinkState();
bool xdLinkIsActive();		// any link session exists (incl. pairing)
bool xdLinkIsLocal();
EvmuDevice *xdLinkSecondDevice();	// local mode only, else nullptr
const std::string& xdLinkSecondPath();	// local mode: VMU 2's image path
std::string xdLinkStatusText();

// Resets pMain (and the second device in local mode) — the "unplug a
// stuck VMU program" affordance. The cable stays attached across a
// reset, like real hardware (EvmuSio reset semantics). Caller holds
// the core mutex.
void xdLinkResetDevices(EvmuDevice *pMain);

#endif // XD_VMU_LINK_H
