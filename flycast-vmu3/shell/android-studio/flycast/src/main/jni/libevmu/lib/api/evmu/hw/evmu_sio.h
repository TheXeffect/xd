/*! \file
 *  \brief EvmuSio serial interface (SIO0/SIO1) peripheral — VMU link spike
 *  \ingroup peripherals
 *
 *  XD VMU LINK SPIKE (2026-12-25): this file does not exist in upstream
 *  libevmu. It implements the smallest real SIO engine needed to bridge
 *  two VMUs in one process, modeled on the behavior of Sega's official
 *  serial communications samples (VMT-72: SioTx/SioRx) and validated
 *  against DreamPotato's shipped VMU-to-VMU implementation:
 *
 *  - The VMU-to-VMU connector cross-wires the two chips: this device's
 *    SIO0 output feeds the peer's SIO1 input, and vice versa. Each
 *    direction is an independent simplex pipe; together they form the
 *    full-duplex link (this is how the BIOS file copy's "RX is a 1-byte
 *    delayed echo of TX" arises: the receiver echoes on its own SIO0).
 *  - Transmit (SIO0): software loads SBUF0 and sets SCON0.CTRL. Bits are
 *    clocked out (LSB/MSB first per SCON0.MSB) at a rate derived from
 *    the shared SBR baud-rate register, but ONLY while the peer has its
 *    SIO1 armed (SCON1.CTRL set) — the sender is the clock master, the
 *    receiver must be listening, exactly as on hardware.
 *  - Receive (SIO1): bits arriving from the peer's SIO0 are shifted
 *    into SBUF1 (per SCON1.MSB). After the 8th bit, hardware sets
 *    SCON1.END and clears SCON1.CTRL (unless SCON1.LEN requests
 *    continuous transfer), and raises EVMU_IRQ_SIO1 if SCON1.IE is set.
 *    The transmit side completes symmetrically (END set, CTRL := LEN,
 *    EVMU_IRQ_SIO0 if enabled).
 *  - Connection detect: attaching the link drives P7.3 (the "external
 *    connector pin 6 / VMU connection" pin) high on both devices, which
 *    is the state the BIOS and the Sega samples test for
 *    ((P7 & 0x0d) == 0x08 means "connected to another VMU").
 *
 *  \author    XD spike, after Falco Girgis' libevmu patterns
 *  \copyright MIT License
 */
#ifndef EVMU_SIO_H
#define EVMU_SIO_H

#include "../types/evmu_peripheral.h"

/*! \name  Type System
 *  \brief Type UUID and cast operators
 *  @{
 */
#define EVMU_SIO_TYPE               (GBL_TYPEID(EvmuSio))            //!< Type UUID for EvmuSio
#define EVMU_SIO(self)              (GBL_CAST(EvmuSio, self))        //!< Function-style GblInstance cast
#define EVMU_SIO_CLASS(klass)       (GBL_CLASS_CAST(EvmuSio, klass)) //!< Function-style GblClass cast
#define EVMU_SIO_GET_CLASS(self)    (GBL_CLASSOF(EvmuSio, self))    //!< Extract EvmuSioClass from GblInstance
//! @}

#define EVMU_SIO_NAME               "sio"   //!< GblObject peripheral name

#define GBL_SELF_TYPE EvmuSio

GBL_DECLS_BEGIN

GBL_FORWARD_DECLARE_STRUCT(EvmuDevice);

/*! \struct  EvmuSioClass
 *  \extends EvmuPeripheralClass
 *  \brief   GblClass VTable structure for EvmuSio
 */
GBL_CLASS_DERIVE_EMPTY(EvmuSio, EvmuPeripheral)

/*! \struct  EvmuSio
 *  \extends EvmuPeripheral
 *  \ingroup peripherals
 *  \brief   Serial interface peripheral (both SIO channels + VMU link)
 *
 *  There are no public members; link state is manipulated through the
 *  EvmuSio_*Link functions below, which operate on whole devices.
 */
GBL_INSTANCE_DERIVE_EMPTY(EvmuSio, EvmuPeripheral)

//! \cond
GBL_PROPERTIES(EvmuSio,
    (connected, GBL_GENERIC, (READ), GBL_BOOL_TYPE)
)
//! \endcond

//! Returns the GblType UUID associated with EvmuSio
EVMU_EXPORT GblType EvmuSio_type (void) GBL_NOEXCEPT;

/*! \name VMU-to-VMU link (the "virtual cable")
 *  \brief Methods for attaching two devices' serial ports to each other
 *  \relatesalso EvmuSio
 *  @{
 */
//! Plugs two devices into each other: cross-wires SIO0->SIO1 both ways
//! and raises the P7.3 connection-detect pin on both devices.
EVMU_EXPORT GblBool EvmuSio_attachLink (EvmuDevice* pDeviceA, EvmuDevice* pDeviceB) GBL_NOEXCEPT;
//! Unplugs the given device from its peer (if any) and drops P7.3.
EVMU_EXPORT void    EvmuSio_detachLink (EvmuDevice* pDevice)                             GBL_NOEXCEPT;
//! Returns GBL_TRUE while the given device's link is attached.
EVMU_EXPORT GblBool EvmuSio_isConnected(const EvmuDevice* pDevice)                       GBL_NOEXCEPT;
//! @}

GBL_DECLS_END

#undef GBL_SELF_TYPE

#endif // EVMU_SIO_H
