#ifndef EVMU_SIO__H
#define EVMU_SIO__H

#include <evmu/hw/evmu_sio.h>

#define EVMU_SIO_(instance)     (GBL_PRIVATE(EvmuSio, instance))
#define EVMU_SIO_PUBLIC_(priv)  (GBL_PUBLIC(EvmuSio, priv))

GBL_DECLS_BEGIN

GBL_FORWARD_DECLARE_STRUCT(EvmuRam_);
GBL_FORWARD_DECLARE_STRUCT(EvmuSio_);

GBL_DECLARE_STRUCT(EvmuSio_) {
    EvmuRam_* pRam;         //!< SFR access for the owning device
    EvmuSio_* pPeer;        //!< Peer's private state while the cable is attached (NULL = unplugged)
    GblBool   connected;    //!< Cable attached (mirrors the P7.3 pin state)

    /* SIO0 transmit engine (this device is clock master for the pair) */
    uint8_t   txBitCount;   //!< Bits of the current byte already clocked out (0-7 while active)
    uint16_t  txCountdown;  //!< CPU cycles until the next SCK1 edge
    GblBool   txClockHigh;  //!< Current SCK phase; a bit moves on the falling edge

    /* SIO1 receive engine state */
    uint8_t   rxBitCount;   //!< Bits of the incoming byte shifted so far (diagnostics)
};

/*! Advances the SIO0 transmit engine by \p cycles emulated CPU cycles.
 *  Called from evmu_cpu.c beside the EvmuTimers__advance() calls. */
void EvmuSio__advance(EvmuSio* pSelf, unsigned cycles);

GBL_DECLS_END

#endif // EVMU_SIO__H
