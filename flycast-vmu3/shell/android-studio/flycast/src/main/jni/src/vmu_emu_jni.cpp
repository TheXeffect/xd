// XD VMU-3: Play VMU mode — JNI bridge to the vendored libevmu core.
//
// libevmu (https://github.com/gyrovorbis/libevmu, MIT, pinned at
// d6f31e4ebc8cb897369e2626f23f65d568dcf874, vendored in ../libevmu)
// emulates the VMU itself (LC86K CPU, flash, LCD, gamepad) and boots the
// GAME file stored in a Flycast VMU flash image (e.g. Chao Adventure)
// under its software-emulated BIOS — no BIOS file is needed or used.
//
// Design rules (from the VMU-1 study and the VMU-3 Milestones 1/2
// findings, see ../../../../../../../VMU_EMU_PLAN.md):
// - A Play VMU session runs ONLY while no Dreamcast game is loaded:
//   Flycast's maple VMU owns the flash image file while a game is
//   loaded, and two writers on one FAT flash image would corrupt it.
//   Entry is refused while a game is loaded, and an Event::Start /
//   Event::Resume listener force-stops (saves + releases) a session if
//   a game is started while one is active.
// - Every image is pre-validated (exact size + FAT/directory sanity)
//   before EvmuFileManager_load(): an unformatted (all-0xFF) image
//   segfaults the loader at the pinned libevmu, which would take the
//   whole app down.
// - Persistence uses the raw 128 KB write-out through
//   EvmuIMemory_readBytes (EvmuFileManager_save() is declared but not
//   implemented at the pin). The write goes to a temp file that is
//   renamed over the original, and also happens automatically every
//   15 s during a session so an app kill loses at most seconds.
// - The VMU Mode button is never forwarded to the emulated gamepad:
//   EXIT_EX is unimplemented in the emulated BIOS and a Mode press
//   blanks the session. Leaving Play VMU (the app's Exit button, or the
//   controller's Start button at the Java layer) is the Mode-equivalent
//   action, handled entirely at the app layer.
// - Fix 3 (vc18): the session runs on a dedicated native thread at a
//   ~60 Hz cadence (see the Fix 3 state comment below). vc17 stepped
//   the emulator from the UI thread's 100 ms poll, which lost emulated
//   time every poll (slow, steppy), delayed input by up to a full poll
//   period ("slow to respond"), and did the autosave's file I/O on the
//   UI thread under the session mutex (the total freeze).

#include <jni.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "emulator.h"	// Event, EventManager, settings
#include "stdclass.h"	// get_writable_data_path (XD VMU-3 Fix 6)
#include "vmu_link.h"	// XD VMU-3 Fix 12: VMU link transport (Wi-Fi + local)

#include <gimbal/core/gimbal_result.h>
#include "evmu/hw/evmu_device.h"
#include "evmu/hw/evmu_lcd.h"
#include "evmu/hw/evmu_gamepad.h"
#include "evmu/types/evmu_ibehavior.h"
#include "evmu/types/evmu_imemory.h"
#include "evmu/fs/evmu_file_manager.h"

#include <android/log.h>
#define VMU3_LOG(...) __android_log_print(ANDROID_LOG_INFO, "XD-VMU3", __VA_ARGS__)

namespace {

constexpr size_t kImageSize = 131072;	// 256 blocks x 512 bytes
constexpr uint64_t kSliceNs = 16666667;	// ~1/60 s
constexpr size_t kLcdPixels = 48 * 32;

// Lifecycle and metadata only. The worker must never wait on this mutex.
// Device ownership passes to the worker until join. On timeout quarantine it.
std::mutex g_mutex;
unsigned g_dcImages = 0; // lifecycle mutex, from before Maple reads through fclose
std::mutex g_commitMutex;
bool g_cancelAutosave = false;
std::timed_mutex g_coreMutex; // serialize libevmu stepping with chooser inspection
EvmuDevice *g_device = nullptr;
std::string g_path;		// image file the active session owns
std::string g_gameName;		// GAME file name inside the image ("" if none)
std::string g_error;		// last start failure, for the UI
std::atomic<bool> g_dcRunning{false};
std::once_flag g_listenOnce;

// ---- XD VMU-3 Fix 3: session runtime -------------------------------------
// vc17 stepped the emulator inside vmuEmuUpdate(), called from
// VmuPresentation's 100 ms poll on the UI thread. That one design
// caused all three faults Xue reported on device:
//  - Speed: stepping happened in bursts at 10 Hz, and each call capped
//    catch-up at 100 ms while the real poll period is 100 ms PLUS the
//    render/effects work done in the same poll — so emulated time was
//    discarded every poll and the VMU ran slow and steppy.
//  - Input latency: the emulated gamepad was only written and consumed
//    during those bursts, so a press waited up to a full poll period
//    (plus render time) before the emulated CPU could see it.
//  - Freeze: the 15 s autosave ran inside vmuEmuUpdate — a 128 KB file
//    write on the UI thread while holding g_mutex, the same mutex the
//    renderer's pixel copy needs. Any stall in that chain froze the
//    whole bottom-screen UI ("just crashed, not doing anything").
// Fix 3: a dedicated thread steps real elapsed time at a ~60 Hz
// cadence, applies the button mask (an atomic stored by
// vmuEmuSetButtons, no lock) immediately before stepping, publishes
// the LCD into a snapshot the UI copies under a tiny lock, and
// autosaves by snapshotting the flash under a brief lock and writing
// the file holding no lock. A heartbeat (g_frameSeq) lets the Java
// side detect a wedged thread; stopping then detaches instead of
// joining forever (see stopEmuThread / g_wedged).
std::thread g_emuThread;
std::atomic<bool> g_emuRun{false};
std::atomic<bool> g_threadDone{true};
std::mutex g_threadMutex;
std::condition_variable g_threadCv;
bool g_wedged = false;		// emu thread stopped responding; device leaked, session dead (guarded by g_mutex)
std::atomic<int> g_buttonMask{0};
// XD VMU-3 Fix 6: second button mask fed by the Android JNI input
// layer (InputDeviceManager_joystickButtonEvent in android_input.cpp)
// — the layer physical gamepad input actually flows through on device
// (the Stage 8 lesson). The Java dispatch forwarding (VmuPresentation
// .handlePlayKey) writes g_buttonMask; the native hook writes this
// one; applyButtonsLocked ORs them, so the two paths can never fight
// over a shared mask. Same bit layout as g_buttonMask.
std::atomic<int> g_padMask{0};
// XD VMU-3 Fix 12: in a same-device link session, which VMU the LCD
// snapshot and the button masks belong to (0 = the session VMU,
// 1 = VMU 2). Only meaningful while xdLinkSecondDevice() != nullptr.
std::atomic<int> g_activeVmu{0};
std::mutex g_lcdMutex;
jint g_lcdFront[kLcdPixels];	// published LCD snapshot (guarded by g_lcdMutex)
bool g_lcdFrontValid = false;	// guarded by g_lcdMutex
std::atomic<uint64_t> g_frameSeq{0};

// ---------------------------------------------------------------------------
// Pre-validation: EvmuFileManager_load() segfaults on an unformatted
// (all-0xFF) image at the pinned libevmu, so never hand it an image that
// has not passed these checks. Layout constants from evmu_fat.h:
// block = 512 bytes, root block 255, directory blocks 241..253,
// directory entries are 32 bytes with the file type in the first byte
// (0x33 = data file, 0xCC = game file, 0x00 = unused).
// ---------------------------------------------------------------------------
bool preValidateImage(const std::string& path, std::string& why)
{
	FILE *f = fopen(path.c_str(), "rb");
	if (f == nullptr) {
		why = "cannot open file";
		return false;
	}
	fseek(f, 0, SEEK_END);
	long size = ftell(f);
	if (size != (long)kImageSize) {
		why = "wrong size (not a 128 KB VMU image)";
		fclose(f);
		return false;
	}
	std::vector<uint8_t> img(kImageSize);
	fseek(f, 0, SEEK_SET);
	if (fread(img.data(), 1, kImageSize, f) != kImageSize) {
		why = "short read";
		fclose(f);
		return false;
	}
	fclose(f);

	// Root block (255) of a formatted VMU is never uniformly erased or
	// zeroed; an unformatted image is all 0xFF and crashes the loader.
	const uint8_t *root = img.data() + 255 * 512;
	bool allFF = true, all00 = true;
	for (int i = 0; i < 512; i++) {
		if (root[i] != 0xFF) allFF = false;
		if (root[i] != 0x00) all00 = false;
	}
	if (allFF || all00) {
		why = "unformatted image (blank root block)";
		return false;
	}

	// Directory sanity: at least one real file entry, and no entry with
	// an unknown type byte (padding entries are all-0x00 or all-0xFF).
	int files = 0;
	for (size_t off = 241 * 512; off + 32 <= 254 * 512; off += 32) {
		const uint8_t *e = img.data() + off;
		uint8_t type = e[0];
		if (type == 0x33 || type == 0xCC) {
			files++;
		} else if (type != 0x00) {
			bool padding = true;
			for (int i = 0; i < 32; i++)
				if (e[i] != 0xFF) { padding = false; break; }
			if (!padding) {
				why = "corrupt directory (bad file type)";
				return false;
			}
		}
	}
	if (files == 0) {
		why = "no files in image";
		return false;
	}
	return true;
}

// Flash read-out half of the write-out for an arbitrary device.
// Caller owns the device (worker or joined lifecycle owner).
bool snapshotFlashOf(EvmuDevice *dev, std::vector<uint8_t>& img)
{
	EvmuIMemory *mem = EVMU_IMEMORY(dev->pFileMgr);
	if (EvmuIMemory_capacity(mem) != kImageSize)
		return false;
	img.assign(kImageSize, 0);
	size_t off = 0;
	while (off < kImageSize) {
		size_t want = std::min<size_t>(4096, kImageSize - off);
		size_t got = want;
		EVMU_RESULT r = EvmuIMemory_readBytes(mem, (EvmuAddress)off, img.data() + off, &got);
		if (!GBL_RESULT_SUCCESS(r) || got != want)
			return false;
		off += got;
	}
	return true;
}

// The session device's flash read-out (the pre-Fix-12 call sites).
bool snapshotFlashLocked(std::vector<uint8_t>& img)
{
	return snapshotFlashOf(g_device, img);
}

// File half of the write-out (temp file + rename over the original).
// Touches no session state, so it is safe to call with no lock held —
// the Fix 3 autosave runs it on the session thread after snapshotting
// the flash under a brief lock.
bool writeImageFile(const std::string& path, const std::vector<uint8_t>& img, bool autosave = false)
{
	std::string tmp = path + ".vmu3tmp";
	FILE *f = fopen(tmp.c_str(), "wb");
	if (f == nullptr)
		return false;
	bool ok = fwrite(img.data(), 1, img.size(), f) == img.size();
	if (fclose(f) != 0)
		ok = false;
	if (!ok) {
		remove(tmp.c_str());
		return false;
	}
	// A delayed temporary-file write must never replace a live Maple image.
    std::lock_guard<std::mutex> commit(g_commitMutex);
    if (autosave && g_cancelAutosave) {
        remove(tmp.c_str());
        return false;
    }
    if (rename(tmp.c_str(), path.c_str()) != 0) {
		remove(tmp.c_str());
		return false;
	}
	return true;
}

// Raw 128 KB write-out (EvmuFileManager_save is unimplemented at the pin).
// Caller holds g_mutex and g_device != nullptr.
bool saveLocked()
{
	std::vector<uint8_t> img;
	if (!snapshotFlashLocked(img))
		return false;
	return writeImageFile(g_path, img);
}

// Worker holds g_coreMutex. Applies a button mask to one device's
// emulated gamepad. Button mask bits: 1=Up 2=Down 4=Left 8=Right 16=A 32=B
// 64=Sleep. Mode is deliberately absent — see the file header.
void applyButtonsTo(EvmuDevice *dev, int mask)
{
	EvmuGamepad *gp = dev->pGamepad;
	// Standalone mode has no speed modifier controls.
    gp->slowMotion = gp->fastForward = 0;
    gp->up    = (mask & 1) != 0;
	gp->down  = (mask & 2) != 0;
	gp->left  = (mask & 4) != 0;
	gp->right = (mask & 8) != 0;
	gp->a     = (mask & 16) != 0;
	gp->b     = (mask & 32) != 0;
	gp->sleep = (mask & 64) != 0;
}

// The device the player is looking at / driving: VMU 2 during a
// same-device link when the UI switched to it, else the session VMU.
// Caller holds g_coreMutex.
EvmuDevice *activeDeviceLocked()
{
	EvmuDevice *second = xdLinkSecondDevice();
	if (second != nullptr && g_activeVmu.load() == 1)
		return second;
	return g_device;
}

// Worker holds g_coreMutex. Applies the latest button mask (written
// lock-free by vmuEmuSetButtons) to the ACTIVE device's emulated
// gamepad; in a same-device link the other VMU gets a zero mask so a
// button held while switching views can never stick on it.
void applyButtonsLocked()
{
	int mask = g_buttonMask.load() | g_padMask.load();
	EvmuDevice *second = xdLinkSecondDevice();
	if (second == nullptr) {
		applyButtonsTo(g_device, mask);
		return;
	}
	EvmuDevice *active = activeDeviceLocked();
	applyButtonsTo(active, mask);
	applyButtonsTo(active == second ? g_device : second, 0);
}

// Worker holds g_coreMutex. Copies the emulated
// LCD into the published snapshot under the snapshot's own short lock,
// so the UI thread's vmuEmuCopyPixels never waits on emulation.
// NOTE: EvmuLcd_pixel() is implemented as (x, y) even though its
// header declares (row, col) — the call below follows the
// implementation (VMU-3 Milestone 2 finding). The snapshot is in the
// same layout and value convention as the passive vmuCopyPixels
// (source row order, white = on, black = off). Fix 4: this snapshot
// is already in true orientation (harness-proven — see
// logs/vmu3-fix4.log), so VmuPresentation's play-mode renderers use
// it as-is; only the passive Flycast source is Y-flipped there.
void publishLcdLocked()
{
	// Fix 12: in a same-device link the snapshot follows the VMU the
	// player is viewing (VMU 1 or VMU 2), not always the session VMU.
	EvmuDevice *active = activeDeviceLocked();
	jint buf[kLcdPixels];
	for (int y = 0; y < 32; y++)
		for (int x = 0; x < 48; x++)
			buf[y * 48 + x] = EvmuLcd_pixel(active->pLcd, x, y) ? (jint)0xFFFFFFFF : (jint)0xFF000000;
	{
		std::lock_guard<std::mutex> lcdLock(g_lcdMutex);
		memcpy(g_lcdFront, buf, sizeof(buf));
		g_lcdFrontValid = true;
	}
	g_frameSeq.fetch_add(1);
}

// The Fix 3 session thread: steps libevmu at real-time speed on a
// ~60 Hz cadence, decoupled from the UI/render poll.
void emuThreadMain()
{
	auto last = std::chrono::steady_clock::now();
	auto lastSave = last;
	auto reportStart = last;
	uint64_t advanced = 0, dropped = 0, frames = 0;
	while (g_emuRun.load()) {
		auto frameStart = std::chrono::steady_clock::now();
		uint64_t elapsed = (uint64_t)std::chrono::duration_cast<std::chrono::nanoseconds>(frameStart - last).count();
		last = frameStart;
		// Cap catch-up after long stalls (e.g. the process was
		// suspended). At a 60 Hz cadence a normal iteration is one
		// slice, so unlike the old 100 ms poll cap this discards no
		// time in practice.
		if (elapsed > 250000000ull) {
            dropped += elapsed - 250000000ull;
            elapsed = 250000000ull;
        }
		bool alive = false;
		{
			std::lock_guard<std::timed_mutex> lock(g_coreMutex);
			if (g_device != nullptr) {
				alive = true;
				applyButtonsLocked();
				uint64_t frameElapsed = elapsed;
				while (elapsed > 0 && g_emuRun.load()) {
					uint64_t step = std::min<uint64_t>(elapsed, kSliceNs);
					EvmuIBehavior_update(EVMU_IBEHAVIOR(g_device), step);
					elapsed -= step;
					advanced += step;
				}
				if (!g_emuRun.load()) break;
				// XD VMU-3 Fix 12: a same-device link's VMU 2 is a
				// real second device — step it with the same time
				// budget so the two VMUs run in lockstep, like the
				// milestone-1 harness's alternating slices. A Wi-Fi
				// link instead advances its shadow + protocol here
				// (the shadow's CPU never runs).
				EvmuDevice *second = xdLinkSecondDevice();
				if (second != nullptr) {
					uint64_t elapsed2 = frameElapsed;
					while (elapsed2 > 0 && g_emuRun.load()) {
						uint64_t step = std::min<uint64_t>(elapsed2, kSliceNs);
						EvmuIBehavior_update(EVMU_IBEHAVIOR(second), step);
						elapsed2 -= step;
					}
					if (!g_emuRun.load()) break;
				}
				xdLinkEmuSlice((unsigned)(frameElapsed * 6 / 1000));	// ns -> 6 MHz cycles
				publishLcdLocked();
			}
		}
		if (!alive)
			break;
		if (frameStart - lastSave >= std::chrono::seconds(15)) {
			lastSave = frameStart;
			// Autosave: snapshot the flash under a brief lock, then
			// write the file holding no lock at all — never on the
			// UI thread, never blocking stepping or rendering.
			std::vector<uint8_t> img;
			std::string path;
			{
				std::lock_guard<std::timed_mutex> lock(g_coreMutex);
				if (g_device != nullptr && snapshotFlashLocked(img))
					path = g_path;
			}
			if (!path.empty() && g_emuRun.load() && !g_dcRunning.load()) {
				bool ok = writeImageFile(path, img, true);
				VMU3_LOG("autosave: ok=%d path=%s", (int)ok, path.c_str());
			}
			// XD VMU-3 Fix 12: VMU 2 of a same-device link autosaves
			// on the same cadence, to its own image file.
			EvmuDevice *second = xdLinkSecondDevice();
			if (second != nullptr) {
				std::vector<uint8_t> img2;
				std::string path2;
				{
					std::lock_guard<std::timed_mutex> lock(g_coreMutex);
					if (xdLinkSecondDevice() == second && snapshotFlashOf(second, img2))
						path2 = xdLinkSecondPath();
				}
				if (!path2.empty() && g_emuRun.load() && !g_dcRunning.load()) {
					bool ok = writeImageFile(path2, img2, true);
					VMU3_LOG("autosave VMU2: ok=%d path=%s", (int)ok, path2.c_str());
				}
			}
		}
		++frames;
        if (frameStart - reportStart >= std::chrono::seconds(2)) {
            auto wall = std::chrono::duration_cast<std::chrono::milliseconds>(frameStart - reportStart).count();
            VMU3_LOG("pace wall_ms=%lld requested_ms=%llu dropped_ms=%llu frames=%llu",
                (long long)wall, (unsigned long long)(advanced/1000000),
                (unsigned long long)(dropped/1000000), (unsigned long long)frames);
            reportStart = frameStart;
            advanced = dropped = frames = 0;
        }
        auto next = frameStart + std::chrono::nanoseconds(kSliceNs);
		auto now = std::chrono::steady_clock::now();
		if (next > now)
			std::this_thread::sleep_for(next - now);
	}
	{
		std::lock_guard<std::mutex> lock(g_threadMutex);
		g_threadDone = true;
	}
	g_threadCv.notify_all();
}

// Caller holds the lifecycle mutex.
void startEmuThread()
{
	{
		std::lock_guard<std::mutex> lock(g_threadMutex);
		g_threadDone = false;
	}
	g_cancelAutosave = false; // previous worker joined before a new start
	g_emuRun = true;
	g_emuThread = std::thread(emuThreadMain);
}

// Stops the session thread. Caller holds g_mutex. If the
// thread does not exit promptly it is wedged inside native code:
// detach it and report failure rather than hanging the caller — in
// vc17 that caller was the UI thread, which is what turned a stall
// into a total freeze. Returns false when the thread wedged.
bool stopEmuThread()
{
	g_emuRun = false;
	if (!g_emuThread.joinable())
		return true;
	bool done;
	{
		std::unique_lock<std::mutex> lock(g_threadMutex);
		done = g_threadCv.wait_for(lock, std::chrono::seconds(1),
				[] { return g_threadDone.load(); });
	}
	if (done) {
		g_emuThread.join();
		return true;
	}
	g_emuThread.detach();
	VMU3_LOG("stop: emu thread wedged, detached; session is dead");
	return false;
}

// XD VMU-3 Fix 12: link teardown shared by stopSession and the
// Unplug JNI call. VMU 2 (same-device link) gets its final save
// BEFORE the link layer destroys it; the detach itself never writes.
// Caller guarantees no concurrent stepping (the session thread is
// stopped, or g_coreMutex is held).
void saveAndStopLink()
{
	if (!xdLinkIsActive())
		return;
	EvmuDevice *second = xdLinkSecondDevice();
	if (second != nullptr) {
		std::vector<uint8_t> img;
		if (snapshotFlashOf(second, img)) {
			bool ok = writeImageFile(xdLinkSecondPath(), img);
			VMU3_LOG("link stop: VMU2 saved=%d path=%s", (int)ok, xdLinkSecondPath().c_str());
		}
	}
	xdLinkStop();
	g_activeVmu = 0;
}

void stopSession()
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_wedged || g_device == nullptr)
        return;
    if (!stopEmuThread()) {
        // The detached worker may resume. Never clear its path, save,
        // destroy or reuse its device, even on a second stop.
        {
            std::lock_guard<std::mutex> commit(g_commitMutex);
            g_cancelAutosave = true;
        }
        // Fix 12: the link socket thread is independent of the wedged
        // worker — stop IT (it never touches a device), but leave the
        // link's devices quarantined with the session device.
        xdLinkAbortSocket();
        g_wedged = true;
        g_error = "Play VMU stopped responding. Restart XD before playing again.";
        return;
    }
	// Fix 12: the session thread is stopped, so the link can be torn
	// down without racing it (VMU 2 saved first — see saveAndStopLink).
	saveAndStopLink();
	bool saved = saveLocked();
	VMU3_LOG("stop: saved=%d path=%s", (int)saved, g_path.c_str());
	g_padMask = 0;	// Fix 6: never carry a held pad button into the next session
	EvmuDevice_unref(g_device);
	g_device = nullptr;
	g_path.clear();
	g_gameName.clear();
}

// A Dreamcast game is being loaded/started: the core is about to own the
// VMU image. Release ours first (save + destroy), synchronously.
void dcEventCallback(Event event, void *)
{
	switch (event) {
	case Event::Start:
	case Event::Resume:
		g_dcRunning = true;
		stopSession();	// no-op if no session is active
		break;
	case Event::Terminate:
		g_dcRunning = false;
		break;
	default:
		break;
	}
}

void ensureListeners()
{
	std::call_once(g_listenOnce, [] {
		EventManager::listen(Event::Start, dcEventCallback);
		EventManager::listen(Event::Resume, dcEventCallback);
		EventManager::listen(Event::Terminate, dcEventCallback);
	});
}

std::string fromJString(JNIEnv *env, jstring s)
{
	if (s == nullptr)
		return std::string();
	const char *chars = env->GetStringUTFChars(s, nullptr);
	std::string out = chars != nullptr ? chars : "";
	if (chars != nullptr)
		env->ReleaseStringUTFChars(s, chars);
	return out;
}

// XD VMU-3 Fix 3 (chooser): validate an image with the same
// pre-validation used before load and, on a throwaway device, read
// its GAME file name. Used by the Settings-side image chooser and by
// import validation; never starts a session and never writes.
bool inspectImage(const std::string& path, std::string& why, std::string& gameName)
{
	if (!preValidateImage(path, why))
		return false;
	EvmuDevice *dev = EvmuDevice_create();
	if (dev == nullptr) {
		why = "out of memory";
		return false;
	}
	EVMU_RESULT r = EvmuFileManager_load(dev->pFileMgr, path.c_str());
	if (!GBL_RESULT_SUCCESS(r)) {
		why = "VMU image failed to load";
		EvmuDevice_unref(dev);
		return false;
	}
	EvmuDirEntry *game = EvmuFileManager_game(dev->pFileMgr);
	if (game != nullptr) {
		char name[13];
		memcpy(name, game->fileName, 12);
		name[12] = '\0';
		gameName = name;
	}
	EvmuDevice_unref(dev);
	return true;
}

} // namespace

// Maple can open files before the Start event. Reserve ownership first,
// then finish the previous standalone session before any Maple reads.
void xdAcquireMapleImages()
{
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        ++g_dcImages;
    }
    stopSession();
}

void xdReleaseMapleImages()
{
    std::lock_guard<std::mutex> lock(g_mutex);
    --g_dcImages;
}

// XD VMU-3 Fix 6: physical gamepad buttons fed from the Android JNI
// input layer (android_input.cpp's joystickButtonEvent — the layer
// Android gamepad input actually flows through; Stage 8 proved the
// Java window-dispatch route is not the whole story on device: in
// vc20 the D-pad reached the VMU but A/B did not, even though
// VmuPresentation.handlePlayKey maps all of them). While a Play VMU
// session runs, the six VMU buttons are routed into the session's pad
// mask and consumed (returns true) so they don't also drive the
// Flycast GUI/gamepad mapping behind the VMU's back; no DC game can
// be loaded during a session (vmuEmuStart refuses), so nothing else
// needs them. Start/Select/Back are NOT intercepted — the Java exit
// paths keep working. Keycodes are Android KeyEvent values.
bool xdVmuPadButton(int keycode, bool pressed)
{
	if (!g_emuRun.load())
		return false;
	int bit;
	switch (keycode) {
	case 19: bit = 1; break;	// KEYCODE_DPAD_UP
	case 20: bit = 2; break;	// KEYCODE_DPAD_DOWN
	case 21: bit = 4; break;	// KEYCODE_DPAD_LEFT
	case 22: bit = 8; break;	// KEYCODE_DPAD_RIGHT
	case 96: bit = 16; break;	// KEYCODE_BUTTON_A
	case 97: bit = 32; break;	// KEYCODE_BUTTON_B
	default: return false;
	}
	int before = g_padMask.load();
	int after = pressed ? (before | bit) : (before & ~bit);
	if (after != before) {
		g_padMask.store(after);
		VMU3_LOG("pad: keycode=%d pressed=%d mask=%d", keycode, (int)pressed, after);
	}
	return true;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuStart(JNIEnv *env, jobject obj, jobjectArray candidates)
{
	ensureListeners();
	std::lock_guard<std::mutex> lock(g_mutex);
	if (g_wedged) {
		g_error = "Play VMU stopped responding last time. Restart XD to play again.";
		VMU3_LOG("start refused: previous session wedged");
		return nullptr;
	}
	if (g_device != nullptr)
		return env->NewStringUTF(g_path.c_str());
	if (g_dcImages != 0 || g_dcRunning || !settings.content.path.empty()) {
		g_error = "A Dreamcast game is loaded. Stop it first, then play the VMU.";
		VMU3_LOG("start refused: DC game loaded");
		return nullptr;
	}

	std::vector<std::string> paths;
	int count = candidates != nullptr ? env->GetArrayLength(candidates) : 0;
	for (int i = 0; i < count; i++) {
		auto js = (jstring)env->GetObjectArrayElement(candidates, i);
		std::string path = fromJString(env, js);
		if (js != nullptr)
			env->DeleteLocalRef(js);
		if (!path.empty())
			paths.push_back(path);
	}

	// XD VMU-3 Fix 6 (round trip): the Dreamcast side's writable VMU
	// root is ALWAYS the core data dir (hostfs::getVmuPath resolves
	// through get_writable_data_path), so an image living anywhere
	// else — a top-level home/ namesake left behind by a file-manager
	// copy or share — is a file Maple never writes. A Play VMU
	// session on such a copy can never round-trip into a game (the
	// vc20 device test: each side kept its own changes). Pass 0
	// therefore considers only candidates under the data dir; pass 1
	// falls back to the rest so an unusual layout still boots.
	const std::string dataDir = get_writable_data_path("");
	VMU3_LOG("start: data dir=%s candidates=%d", dataDir.c_str(), (int)paths.size());
	std::string firstLoadable;
	for (int pass = 0; pass < 2 && g_device == nullptr; pass++) {
		for (const std::string& path : paths) {
			if (g_device != nullptr)
				break;
			bool inData = path.compare(0, dataDir.size(), dataDir) == 0;
			if ((pass == 0) != inData)
				continue;
			std::string why;
			if (!preValidateImage(path, why)) {
				VMU3_LOG("start: skip %s (%s)", path.c_str(), why.c_str());
				g_error = "Unusable VMU image: " + why;
				continue;
			}
			EvmuDevice *dev = EvmuDevice_create();
			if (dev == nullptr)
				continue;
			EVMU_RESULT r = EvmuFileManager_load(dev->pFileMgr, path.c_str());
			if (!GBL_RESULT_SUCCESS(r)) {
				VMU3_LOG("start: load failed for %s (result %d)", path.c_str(), (int)r);
				g_error = "VMU image failed to load";
				EvmuDevice_unref(dev);
				continue;
			}
			EvmuDirEntry *game = EvmuFileManager_game(dev->pFileMgr);
			if (game != nullptr) {
				char name[13];
				memcpy(name, game->fileName, 12);
				name[12] = '\0';
				g_gameName = name;
				g_device = dev;
				g_path = path;
				break;
			}
			// Loadable but no GAME file: remember it as a fallback and
			// keep looking for an image that actually has a game.
			if (firstLoadable.empty())
				firstLoadable = path;
			EvmuDevice_unref(dev);
		}
	}

	if (g_device == nullptr && !firstLoadable.empty()) {
		EvmuDevice *dev = EvmuDevice_create();
		if (dev != nullptr) {
			EVMU_RESULT r = EvmuFileManager_load(dev->pFileMgr, firstLoadable.c_str());
			if (GBL_RESULT_SUCCESS(r)) {
				g_device = dev;
				g_path = firstLoadable;
				g_gameName.clear();
			} else {
				EvmuDevice_unref(dev);
			}
		}
	}

	if (g_device == nullptr) {
		if (g_error.empty())
			g_error = "No VMU image found";
		VMU3_LOG("start failed: %s", g_error.c_str());
		return nullptr;
	}

	EvmuIBehavior_reset(EVMU_IBEHAVIOR(g_device));
	// Fix 3: fresh input/LCD/heartbeat state, then hand the session to
	// its dedicated thread. All device initialization precedes thread creation.
	g_buttonMask = 0;
	g_padMask = 0;	// Fix 6: native pad mask starts clean too
	{
		std::lock_guard<std::mutex> lcdLock(g_lcdMutex);
		g_lcdFrontValid = false;
	}
	g_frameSeq = 0;
	g_activeVmu = 0;	// Fix 12: a fresh session always views VMU 1
	g_error.clear();
	VMU3_LOG("start: path=%s game=%s", g_path.c_str(), g_gameName.c_str());
	startEmuThread();
	return env->NewStringUTF(g_path.c_str());
}

extern "C" JNIEXPORT void JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuStop(JNIEnv *env, jobject obj)
{
	stopSession();
}

extern "C" JNIEXPORT jboolean JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuIsActive(JNIEnv *env, jobject obj)
{
	return g_emuRun.load() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuUpdate(JNIEnv *env, jobject obj)
{
	// XD VMU-3 Fix 3: stepping moved to the native session thread
	// (emuThreadMain). Kept as a no-op so any older call site stays
	// harmless; VmuPresentation no longer calls it.
}

// Button mask bits (mirrored in VmuPresentation): 1=Up 2=Down 4=Left
// 8=Right 16=A 32=B 64=Sleep. Mode is deliberately absent — see header.
extern "C" JNIEXPORT void JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuSetButtons(JNIEnv *env, jobject obj, jint mask)
{
	// Fix 3: lock-free atomic store. The session thread applies the
	// mask to the emulated gamepad right before its next step slice
	// (at most ~1/60 s later), instead of a press waiting for the old
	// 100 ms UI poll to run vmuEmuUpdate — the "slow to respond" fix.
	g_buttonMask.store(mask);
}

// Fills pixels from the snapshot the session thread publishes after
// every step iteration (see publishLcdLocked), in the same layout and
// value convention as the passive vmuCopyPixels (source row order,
// white = on, black = off). Only the snapshot's own short lock is
// taken, so rendering never blocks — or is blocked by — emulation.
extern "C" JNIEXPORT jboolean JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuCopyPixels(JNIEnv *env, jobject obj, jintArray pixels)
{
	if (pixels == nullptr)
		return JNI_FALSE;
	if (env->GetArrayLength(pixels) < (jsize)kLcdPixels)
		return JNI_FALSE;
	std::lock_guard<std::mutex> lcdLock(g_lcdMutex);
	if (!g_lcdFrontValid)
		return JNI_FALSE;
	env->SetIntArrayRegion(pixels, 0, (jsize)kLcdPixels, g_lcdFront);
	return JNI_TRUE;
}

extern "C" JNIEXPORT jlong JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuFrameSeq(JNIEnv *env, jobject obj)
{
	// Fix 3 heartbeat: number of LCD frames the session thread has
	// published. VmuPresentation watches it to detect a wedged thread
	// and end the mode gracefully instead of freezing the screen.
	return (jlong)g_frameSeq.load();
}

extern "C" JNIEXPORT jstring JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuInspectImage(JNIEnv *env, jobject obj, jstring path)
{
	// XD VMU-3 Fix 3 (chooser): returns the image's GAME file name
	// ("" when the image is valid but holds no game), or null when
	// the image is unusable. Uses the same pre-validation as session
	// start; see inspectImage().
	std::lock_guard<std::mutex> lock(g_mutex);
	// Bound the background chooser wait if the emulator stalls.
    std::unique_lock<std::timed_mutex> core(g_coreMutex, std::chrono::milliseconds(75));
    if (g_wedged || !core.owns_lock()) return nullptr;
    std::string why, gameName;
	if (!inspectImage(fromJString(env, path), why, gameName))
		return nullptr;
	return env->NewStringUTF(gameName.c_str());
}

extern "C" JNIEXPORT jstring JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuLastError(JNIEnv *env, jobject obj)
{
	std::lock_guard<std::mutex> lock(g_mutex);
	return env->NewStringUTF(g_error.c_str());
}

extern "C" JNIEXPORT jstring JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuEmuGameName(JNIEnv *env, jobject obj)
{
	std::lock_guard<std::mutex> lock(g_mutex);
	return env->NewStringUTF(g_gameName.c_str());
}

// ---- XD VMU-3 Fix 12: VMU link JNI -------------------------------------
// The link attaches to the LIVE Play VMU session (its VMU is the one
// that gets plugged in), so every start requires a running session.
// Start calls return an error string ("" = started; progress then
// flows through vmuLinkState/vmuLinkStatus). Device-touching calls
// take g_mutex (lifecycle) plus a bounded g_coreMutex, the chooser
// inspector's pattern, so they can never hang the UI thread.

namespace {

bool linkReadyLocked()
{
	return g_device != nullptr && g_emuRun.load() && !g_wedged;
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkHostWifi(JNIEnv *env, jobject obj)
{
	std::lock_guard<std::mutex> lock(g_mutex);
	if (!linkReadyLocked())
		return env->NewStringUTF("Start Play VMU first, then link");
	std::unique_lock<std::timed_mutex> core(g_coreMutex, std::chrono::milliseconds(500));
	if (!core.owns_lock())
		return env->NewStringUTF("VMU busy — try again in a second");
	std::string err;
	if (!xdLinkWifiStart(g_device, g_path, true, "", err))
		return env->NewStringUTF(err.c_str());
	VMU3_LOG("link: hosting on port %d", XD_LINK_PORT);
	return env->NewStringUTF("");
}

extern "C" JNIEXPORT jstring JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkJoinWifi(JNIEnv *env, jobject obj, jstring ip)
{
	std::lock_guard<std::mutex> lock(g_mutex);
	if (!linkReadyLocked())
		return env->NewStringUTF("Start Play VMU first, then link");
	std::string ipStr = fromJString(env, ip);
	if (ipStr.empty())
		return env->NewStringUTF("No host address given");
	std::unique_lock<std::timed_mutex> core(g_coreMutex, std::chrono::milliseconds(500));
	if (!core.owns_lock())
		return env->NewStringUTF("VMU busy — try again in a second");
	std::string err;
	if (!xdLinkWifiStart(g_device, g_path, false, ipStr, err))
		return env->NewStringUTF(err.c_str());
	VMU3_LOG("link: joining %s", ipStr.c_str());
	return env->NewStringUTF("");
}

extern "C" JNIEXPORT jstring JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkLocal(JNIEnv *env, jobject obj, jobjectArray candidates)
{
	std::lock_guard<std::mutex> lock(g_mutex);
	if (!linkReadyLocked())
		return env->NewStringUTF("Start Play VMU first, then link");
	// VMU 2 must be a DIFFERENT image file than the session's (two
	// devices writing one file would corrupt it). Prefer the first
	// other image that holds a VMU game (link features live in the
	// games); fall back to any other loadable image.
	std::string firstLoadable, chosen;
	int count = candidates != nullptr ? env->GetArrayLength(candidates) : 0;
	for (int i = 0; i < count; i++) {
		auto js = (jstring)env->GetObjectArrayElement(candidates, i);
		std::string path = fromJString(env, js);
		if (js != nullptr)
			env->DeleteLocalRef(js);
		if (path.empty() || path == g_path)
			continue;
		std::string why, gameName;
		if (!inspectImage(path, why, gameName))
			continue;
		if (firstLoadable.empty())
			firstLoadable = path;
		if (!gameName.empty()) {
			chosen = path;
			break;
		}
	}
	if (chosen.empty())
		chosen = firstLoadable;
	if (chosen.empty())
		return env->NewStringUTF("No second VMU image found — import another VMU image first");
	std::unique_lock<std::timed_mutex> core(g_coreMutex, std::chrono::milliseconds(500));
	if (!core.owns_lock())
		return env->NewStringUTF("VMU busy — try again in a second");
	std::string err;
	if (!xdLinkLocalStart(g_device, chosen, err))
		return env->NewStringUTF(err.c_str());
	VMU3_LOG("link: local VMU2=%s", chosen.c_str());
	return env->NewStringUTF("");
}

extern "C" JNIEXPORT void JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkStop(JNIEnv *env, jobject obj)
{
	std::lock_guard<std::mutex> lock(g_mutex);
	if (g_wedged)
		return;	// devices quarantined; the socket was already aborted
	std::unique_lock<std::timed_mutex> core(g_coreMutex, std::chrono::milliseconds(500));
	if (!core.owns_lock()) {
		VMU3_LOG("link stop: core busy, skipped");
		return;
	}
	saveAndStopLink();
}

extern "C" JNIEXPORT jint JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkState(JNIEnv *env, jobject obj)
{
	return (jint)xdLinkState();
}

extern "C" JNIEXPORT jstring JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkStatus(JNIEnv *env, jobject obj)
{
	return env->NewStringUTF(xdLinkStatusText().c_str());
}

extern "C" JNIEXPORT jstring JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkSecondPath(JNIEnv *env, jobject obj)
{
	return env->NewStringUTF(xdLinkSecondPath().c_str());
}

// Switches which VMU of a same-device link is on screen / on the pad
// (0 = VMU 1, 1 = VMU 2). Held buttons are cleared on both masks so a
// press can never stick across the switch.
extern "C" JNIEXPORT void JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkSetActive(JNIEnv *env, jobject obj, jint which)
{
	if (xdLinkSecondDevice() == nullptr)
		return;
	g_activeVmu = which == 1 ? 1 : 0;
	g_buttonMask = 0;
	g_padMask = 0;
	VMU3_LOG("link: viewing VMU %d", (int)g_activeVmu.load());
}

extern "C" JNIEXPORT jint JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkActive(JNIEnv *env, jobject obj)
{
	return xdLinkSecondDevice() != nullptr ? (jint)g_activeVmu.load() : 0;
}

// The stuck-link escape hatch: resets the VMU program (and VMU 2 in
// a same-device link) without unplugging the cable — for a game
// left polling a dead link, exactly like yanking and re-seating a
// real VMU. The session keeps running.
extern "C" JNIEXPORT void JNICALL Java_com_flycast_emulator_emu_JNIdc_vmuLinkReset(JNIEnv *env, jobject obj)
{
	std::lock_guard<std::mutex> lock(g_mutex);
	if (!linkReadyLocked())
		return;
	std::unique_lock<std::timed_mutex> core(g_coreMutex, std::chrono::milliseconds(500));
	if (!core.owns_lock())
		return;
	xdLinkResetDevices(g_device);
	g_buttonMask = 0;
	g_padMask = 0;
	VMU3_LOG("link: VMU reset from UI");
}
