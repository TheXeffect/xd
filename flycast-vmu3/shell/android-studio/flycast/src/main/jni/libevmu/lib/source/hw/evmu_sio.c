/* XD VMU LINK SPIKE (2026-12-25): SIO engine for libevmu.
 *
 * Upstream libevmu has no serial peripheral at all: SCON0/SCON1 writes
 * land in evmu_ram.c as no-op cases, nothing shifts bits, and the
 * transfer-end flag can never be set. This file implements the smallest
 * real engine, following the semantics of Sega's official serial
 * samples (SioTx/SioRx, VMT-72) as realized by DreamPotato's shipped
 * VMU-to-VMU support:
 *
 *   - This device's SIO0 is the transmit/clock-master channel; the
 *     peer's SIO1 is the receive channel (the connector cross-wires
 *     them, and the reverse pair carries traffic back the other way).
 *   - A transfer only clocks while BOTH sides have their control bit
 *     set: SCON0.CTRL here (sender ready) and SCON1.CTRL on the peer
 *     (receiver armed). If the receiver never arms, the sender waits
 *     with CTRL set, as the sample code expects (it polls CTRL).
 *   - Bit timing derives from the shared SBR register: one SCK half
 *     period is (256 - SBR) CPU cycles, one bit per full period.
 *   - On the 8th bit both sides complete: END flag set, CTRL cleared
 *     (or kept if the LEN bit requests continuous transfer), and the
 *     channel's IRQ is raised when its IE bit is set. SBUF0 is read
 *     but never modified by sending; received bits are shifted into
 *     SBUF1, replacing its previous contents bit by bit.
 *   - A receive that completes while END is still set from the
 *     previous byte raises the OV (overrun) flag.
 *
 * The engine is advanced from the CPU's per-instruction timing path
 * (EvmuSio__advance calls sit next to the EvmuTimers__advance calls
 * in evmu_cpu.c), so transfers progress at emulated-time speed in
 * both the running and HALT-waiting states.
 */
#include <evmu/hw/evmu_sio.h>
#include <evmu/hw/evmu_device.h>
#include <evmu/hw/evmu_pic.h>
#include <evmu/hw/evmu_sfr.h>
#include <evmu/hw/evmu_address_space.h>
#include "evmu_sio_.h"
#include "evmu_device_.h"
#include "evmu_ram_.h"

#define SIO_SFR_(ram_, addr) ((ram_)->sfr[EVMU_SFR_OFFSET(addr)])

/* Spike diagnostics: when EVMU_SIO_TRACE is set in the environment,
 * every completed byte is printed to stderr from inside the engine
 * (the only place byte completions can't be missed). */
#include <stdio.h>
#include <stdlib.h>
static int EvmuSio_trace_(void) {
    static int cached = -1;
    if(cached < 0) cached = getenv("EVMU_SIO_TRACE") ? 1 : 0;
    return cached;
}

/* Delivers one bit into this device's SIO1 receiver. Called by the
 * peer's transmit engine; isEnd is set on the 8th bit of a byte. */
static void EvmuSio_receiveBit_(EvmuSio* pSelf, GblBool bit, GblBool isEnd) {
    EvmuSio_* pSelf_ = EVMU_SIO_(pSelf);
    EvmuRam_* pRam_   = pSelf_->pRam;

    EvmuWord* pSbuf1 = &SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SBUF1);
    if(SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SCON1) & EVMU_SFR_SCON1_MSB_MASK)
        *pSbuf1 = (EvmuWord)((*pSbuf1 << 1) | (bit ? 1u : 0u));
    else
        *pSbuf1 = (EvmuWord)((bit ? 0x80u : 0u) | (*pSbuf1 >> 1));

    if(!isEnd) {
        pSelf_->rxBitCount++;
        return;
    }
    pSelf_->rxBitCount = 0;

    if(EvmuSio_trace_())
        fprintf(stderr, "SIO-RX byte complete: SBUF1=0x%02x\n",
                (unsigned)*pSbuf1);

    EvmuWord* pScon1 = &SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SCON1);
    EvmuWord   scon1  = *pScon1;
    if(scon1 & EVMU_SFR_SCON1_END_MASK)
        scon1 |= EVMU_SFR_SCON1_OV_MASK;    // previous byte never picked up
    scon1 |= EVMU_SFR_SCON1_END_MASK;
    if(scon1 & EVMU_SFR_SCON1_LEN_MASK)
        scon1 |= EVMU_SFR_SCON1_CTRL_MASK;  // continuous: stay armed
    else
        scon1 &= (EvmuWord)~EVMU_SFR_SCON1_CTRL_MASK;
    *pScon1 = scon1;

    if(scon1 & EVMU_SFR_SCON1_IE_MASK) {
        EvmuDevice* pDevice = EvmuPeripheral_device(EVMU_PERIPHERAL(pSelf));
        EvmuPic_raiseIrq(pDevice->pPic, EVMU_IRQ_SIO1);
    }
}

/* Clocks one bit out of this device's SIO0 into the peer's SIO1. */
static void EvmuSio_sendBit_(EvmuSio* pSelf) {
    EvmuSio_* pSelf_ = EVMU_SIO_(pSelf);
    EvmuRam_* pRam_   = pSelf_->pRam;

    const EvmuWord scon0  = SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SCON0);
    const unsigned bitIdx = (scon0 & EVMU_SFR_SCON0_MSB_MASK)
                                ? (7u - pSelf_->txBitCount)
                                : pSelf_->txBitCount;
    const GblBool  bit    = (SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SBUF0) >> bitIdx) & 1u;
    const GblBool  isEnd  = (pSelf_->txBitCount == 7);

    if(EvmuSio_trace_() && isEnd)
        fprintf(stderr, "SIO-TX byte complete: SBUF0=0x%02x\n",
                (unsigned)SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SBUF0));

    EvmuSio_receiveBit_(EVMU_SIO_PUBLIC_(pSelf_->pPeer), bit, isEnd);

    if(!isEnd) {
        pSelf_->txBitCount++;
        return;
    }
    pSelf_->txBitCount = 0;

    EvmuWord newScon0 = scon0 | EVMU_SFR_SCON0_END_MASK;
    if(scon0 & EVMU_SFR_SCON0_LEN_MASK)
        newScon0 |= EVMU_SFR_SCON0_CTRL_MASK;   // continuous transfer
    else
        newScon0 &= (EvmuWord)~EVMU_SFR_SCON0_CTRL_MASK;
    SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SCON0) = newScon0;

    if(newScon0 & EVMU_SFR_SCON0_IE_MASK) {
        EvmuDevice* pDevice = EvmuPeripheral_device(EVMU_PERIPHERAL(pSelf));
        EvmuPic_raiseIrq(pDevice->pPic, EVMU_IRQ_SIO0);
    }
}

/* Advances this device's SIO0 transmit engine by the given number of
 * emulated CPU cycles. Called from evmu_cpu.c beside the timer ticks. */
void EvmuSio__advance(EvmuSio* pSelf, unsigned cycles) {
    EvmuSio_* pSelf_ = EVMU_SIO_(pSelf);
    if(!pSelf_->connected || !pSelf_->pPeer)
        return;

    EvmuRam_* pRam_ = pSelf_->pRam;
    if(!(SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SCON0) & EVMU_SFR_SCON0_CTRL_MASK)) {
        // Software stopped (or never started) the transfer: idle engine.
        pSelf_->txBitCount  = 0;
        pSelf_->txCountdown = 0;
        pSelf_->txClockHigh = GBL_TRUE;
        return;
    }

    // No clock is generated until the peer's receiver is armed.
    if(!(pSelf_->pPeer->pRam->sfr[EVMU_SFR_OFFSET(EVMU_ADDRESS_SFR_SCON1)] &
         EVMU_SFR_SCON1_CTRL_MASK))
        return;

    const uint16_t halfPeriod =
        (uint16_t)(256u - SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SBR));

    for(unsigned i = 0; i < cycles; ++i) {
        if(pSelf_->txCountdown == 0)
            pSelf_->txCountdown = halfPeriod;
        if(--pSelf_->txCountdown == 0) {
            pSelf_->txClockHigh = !pSelf_->txClockHigh;
            if(!pSelf_->txClockHigh)
                EvmuSio_sendBit_(pSelf);
            // The byte may have completed and dropped CTRL (LEN=0):
            // stop clocking until software starts the next byte.
            if(!(SIO_SFR_(pRam_, EVMU_ADDRESS_SFR_SCON0) &
                 EVMU_SFR_SCON0_CTRL_MASK))
                break;
        }
    }
}

EVMU_EXPORT GblBool EvmuSio_isConnected(const EvmuDevice* pDevice) {
    if(!pDevice || !pDevice->pSio)
        return GBL_FALSE;
    return EVMU_SIO_(pDevice->pSio)->connected;
}

EVMU_EXPORT void EvmuSio_detachLink(EvmuDevice* pDevice) {
    if(!pDevice || !pDevice->pSio)
        return;
    EvmuSio_* pSelf_ = EVMU_SIO_(pDevice->pSio);
    if(pSelf_->pPeer) {
        EvmuSio_* pPeer_ = pSelf_->pPeer;
        pPeer_->pPeer      = NULL;
        pPeer_->connected  = GBL_FALSE;
        pPeer_->txBitCount = 0;
        pPeer_->rxBitCount = 0;
        SIO_SFR_(pPeer_->pRam, EVMU_ADDRESS_SFR_P7) &=
            (EvmuWord)~EVMU_SFR_P7_P73_MASK;
        pSelf_->pPeer = NULL;
    }
    pSelf_->connected  = GBL_FALSE;
    pSelf_->txBitCount = 0;
    pSelf_->rxBitCount = 0;
    SIO_SFR_(pSelf_->pRam, EVMU_ADDRESS_SFR_P7) &=
        (EvmuWord)~EVMU_SFR_P7_P73_MASK;
}

EVMU_EXPORT GblBool EvmuSio_attachLink(EvmuDevice* pDeviceA, EvmuDevice* pDeviceB) {
    if(!pDeviceA || !pDeviceB || pDeviceA == pDeviceB)
        return GBL_FALSE;
    if(!pDeviceA->pSio || !pDeviceB->pSio)
        return GBL_FALSE;

    EvmuSio_detachLink(pDeviceA);
    EvmuSio_detachLink(pDeviceB);

    EvmuSio_* pA_ = EVMU_SIO_(pDeviceA->pSio);
    EvmuSio_* pB_ = EVMU_SIO_(pDeviceB->pSio);
    pA_->pPeer = pB_;
    pB_->pPeer = pA_;
    pA_->connected = GBL_TRUE;
    pB_->connected = GBL_TRUE;

    // P7.3 high on both devices is the "plugged into another VMU"
    // state the BIOS and Sega's samples test for ((P7 & 0x0d) == 0x08,
    // with P7.0 and P7.2 low: not docked in a controller).
    SIO_SFR_(pA_->pRam, EVMU_ADDRESS_SFR_P7) |= EVMU_SFR_P7_P73_MASK;
    SIO_SFR_(pB_->pRam, EVMU_ADDRESS_SFR_P7) |= EVMU_SFR_P7_P73_MASK;
    return GBL_TRUE;
}

static GBL_RESULT EvmuSio_GblObject_constructed_(GblObject* pSelf) {
    GBL_CTX_BEGIN(NULL);

    GBL_VCALL_DEFAULT(EvmuPeripheral, base.pFnConstructed, pSelf);
    GblObject_setName(pSelf, EVMU_SIO_NAME);

    GBL_CTX_END();
}

static GBL_RESULT EvmuSio_IBehavior_reset_(EvmuIBehavior* pSelf) {
    GBL_CTX_BEGIN(pSelf);
    GBL_VCALL_DEFAULT(EvmuIBehavior, pFnReset, pSelf);

    EvmuSio_* pSelf_ = EVMU_SIO_(pSelf);
    pSelf_->txBitCount  = 0;
    pSelf_->txCountdown = 0;
    pSelf_->txClockHigh = GBL_TRUE;
    pSelf_->rxBitCount  = 0;
    // The cable stays attached across a reset, like real hardware.

    GBL_CTX_END();
}

static GBL_RESULT EvmuSioClass_init_(GblClass* pClass, const void* pUd) {
    GBL_UNUSED(pUd);
    GBL_CTX_BEGIN(NULL);

    GBL_OBJECT_CLASS(pClass)   ->pFnConstructed = EvmuSio_GblObject_constructed_;
    EVMU_IBEHAVIOR_CLASS(pClass)->pFnReset      = EvmuSio_IBehavior_reset_;

    GBL_CTX_END();
}

EVMU_EXPORT GblType EvmuSio_type(void) {
    static GblType type = GBL_INVALID_TYPE;

    /* No interface entries here: the EvmuIBehavior interface is
     * registered once by the EvmuPeripheral base class, and this
     * class only overrides its pFnReset (see EvmuSioClass_init_),
     * exactly like EvmuBattery and the other peripherals. */
    const static GblTypeInfo info = {
        .classSize           = sizeof(EvmuSioClass),
        .pFnClassInit        = EvmuSioClass_init_,
        .instanceSize        = sizeof(EvmuSio),
        .instancePrivateSize = sizeof(EvmuSio_)
    };

    if(GBL_UNLIKELY(type == GBL_INVALID_TYPE)) {
        type = GblType_register(GblQuark_internStatic("EvmuSio"),
                                EVMU_PERIPHERAL_TYPE,
                                &info,
                                GBL_TYPE_FLAG_TYPEINFO_STATIC);
    }

    return type;
}
