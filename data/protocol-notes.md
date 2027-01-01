# Healthkeep 280 / `healthkeep.smart_scale` — protocol knowledge

Working notes for the Healthkeep smart scale support in openScale. Sources: openScale debug
logs, Fitdays (vendor app) report screenshots, the checked-in HCI capture `../btsnoop_hci.log`,
and the current `HealthKeep280Handler` / `StandardImpedanceLib` implementations.

Status: **protocol decoded from the HCI capture** (see below). Implementation follows on the
`nano-healthkeep-decode` branch.

## Source material in this folder

| File | Content |
|---|---|
| `openscale_session_0800.txt` | openScale 3.1.5 debug log, 2027-01-01 08:00–08:02, one full weigh-in (99.01 kg) |
| `openscale_session_1505.txt` | openScale log header only, 2027-01-01 15:05, Bluetooth developer mode enabled |
| `fitdays_17379.jpg` | Fitdays report, Male / 32 / 185 cm, 2027-01-01 15:08:47 |
| `fitdays_17380.jpg` / `fitdays_17381.jpg` | Further Fitdays reports, 15:10 / 15:11 |
| `../btsnoop_hci.log` | HCI snoop capture (btsnoop v1, datalink 1002 = HCI UART H4), 448139 bytes, 9834 packets. Contains the complete FITdays and openScale GATT traffic, including the continuation indications missing from the openScale log. |

Privacy note: the logs contain the scale's Bluetooth MAC address and personal health data.
Keep the repository private or anonymise before publishing.

## Transport

BLE GATT. The scale exposes standard services (Generic Access `0x1800`, GATT `0x1801`, Device
Information `0x180A`) plus two vendor services:

| Service | Handles | UUID |
|---|---|---|
| vendor 1 | `0x001B–0x0023` | `0000FFB0-0000-1000-8000-00805F9B34FB` |
| vendor 2 | `0x0024–0xFFFF` | custom 128-bit UUID (not needed for measurement) |

Within service `0xFFB0`:

| Characteristic | Value handle | Direction | Used for |
|---|---|---|---|
| `0xFFB1` | `0x001D` | write | commands / profile |
| `0xFFB2` | `0x001F` | notify | live weight frames (`0xA2`) |
| `0xFFB3` | `0x0022` | indicate | status (`0xA1`, `0xA0`) and final measurement (`0xA3`) |

The scale's System ID reads as its MAC address (`F0:2C:59:FF:54:B5`); model string `FG2001B-A`,
firmware/hardware `1.0.1`.

openScale's existing profile write on FFB1 (`AC 02 FB <sex> <age> <height> CC <chk>`) is accepted
by the scale and is sufficient to trigger measurements; keep it.

## PDU and message structure (verified against the HCI capture)

Every BLE PDU is 20 bytes:

```
byte 0     message sequence number (same for all fragments of one message)
byte 1     payload length N (payload = N bytes after the command byte)
byte 2     fragment index (0 = first PDU, 1 = continuation, ...)
bytes 3-18 message data chunk (command byte + payload chunk, zero padded)
byte 19    checksum = sum(bytes 3..18) & 0x1F   (verified on 368/368 captured PDUs)
```

A message is `command byte + N payload bytes`, split across PDUs. Each PDU carries at most 16
data bytes (bytes 3..18). Single-PDU messages have fragment index 0 and unused data bytes are
zero padded. The checksum covers the data bytes including zero padding.

Frame types seen:

- `0xA2` live weight (notify FFB2), N = 7. Payload: `status, 0x19, weight BE24 grams, 00 00`.
  Status `01`/`02` = weighing, `03` = stable.
- `0xA1` status (indicate FFB3), N = 10. Constant in all captures; meaning unknown.
- `0xA0` short status (indicate FFB3), N = 3. Payload `01 00 00` / `02 00 00`; meaning unknown.
- `0xA3` final measurement (indicate FFB3). Two variants, see below.

## `0xA3` final measurement — full variant (this scale)

N = 26, message = 27 bytes, split into two PDUs (16 + 11 data bytes). Payload layout:

| Payload offset | Size | Meaning |
|---|---|---|
| 0 | 1 | marker `0x19` |
| 1–3 | 3 | weight, big-endian uint24, grams |
| 4 | 1 | heart rate (0 = not measured) |
| 5–6 | 2 | BE uint16, whole ohms — word A, frequency 1 (trunk or total impedance; exact semantic unconfirmed) |
| 7–8 | 2 | BE uint16 ÷ 10 = Ω — limb 1, frequency 1 (arm) |
| 9–10 | 2 | BE uint16 ÷ 10 = Ω — limb 2, frequency 1 (arm) |
| 11–12 | 2 | BE uint16 ÷ 10 = Ω — limb 3, frequency 1 (leg) |
| 13–14 | 2 | BE uint16 ÷ 10 = Ω — limb 4, frequency 1 (leg) |
| 15–16 | 2 | BE uint16, whole ohms — word B, frequency 2 |
| 17–18 | 2 | BE uint16 ÷ 10 = Ω — limb 1, frequency 2 (arm) |
| 19–20 | 2 | BE uint16 ÷ 10 = Ω — limb 2, frequency 2 (arm) |
| 21–22 | 2 | BE uint16 ÷ 10 = Ω — limb 3, frequency 2 (leg) |
| 23–24 | 2 | BE uint16 ÷ 10 = Ω — limb 4, frequency 2 (leg) |
| 25 | 1 | `0x00` |

Limb order inferred from the Fitdays impedance table (arms show higher impedance than legs).
Frequency 1 ≈ 5 kHz (low), frequency 2 ≈ 50 kHz (high).

Whole-body (foot-to-foot) impedance, following the DrTrustSSW532 handler pattern:
`trunk + right leg + left leg` = word A/B + the last two limb words of each frequency.

## `0xA3` short variant (upstream `HealthKeep280HandlerTest` capture)

N = 8, single PDU. Payload: `00, weight BE24 grams, heart rate, impedance BE16 whole ohms, 00`.
Example `CF 08 00 A3 00 01 C6 B0 44 01 65 … 04` → 116.40 kg, 68 bpm, 357 Ω. No limb data, so
no segment-based whole-body impedance can be computed; use the impedance word directly.

## Decoded measurements from the HCI capture

Timestamps below are UTC; the btsnoop epoch conversion is off by 12 days, but time-of-day
matches the Fitdays reports exactly (14:08:47 UTC = 15:08:47 Europe/Vienna).

| Fitdays report | Weight | Word A / B (Ω) | Limbs freq 1 (Ω) | Limbs freq 2 (Ω) | Whole-body Z low | Whole-body Z high |
|---|---|---|---|---|---|---|
| 17379, 15:08:47 | 100.38 kg | 210 / 195 | 257.5, 247.5, 224.0, 226.0 | 225.5, 214.5, 196.0, 199.0 | 660.0 | 590.0 |
| 17380, 15:10:09 | 100.47 kg | 200 / 200 | 270.0, 256.0, 224.0, 225.0 | 233.0, 219.0, 198.0, 197.0 | 649.0 | 595.0 |
| 17381, 15:11:02 | 101.08 kg | 230 / 205 | 249.5, 241.5, 226.5, 225.5 | 214.0, 209.0, 197.0, 201.0 | 682.0 | 603.0 |

All limb values match the Fitdays "Bioelectrical impedance" tables, confirming the layout.

## Why body composition was missing, and the implementation approach

The scale does **not** transmit ready-made body fat/water/muscle values; Fitdays computes them
on the phone from the impedances with a proprietary algorithm. The old handler read word A as
a generic impedance and fed it to `StandardImpedanceLib`, which expects roughly 500 ± 100 Ω
total impedance. At ~115–210 Ω that produced impossible values (fat-free mass above body
weight), which the handler then clamped — hence `water=80.0` and `bone=10.0` in the log instead
of real measurements.

Implementation on the feature branch:

1. Reassemble multi-PDU messages and verify the `& 0x1F` checksum; ignore invalid PDUs.
2. Parse weight, heart rate and all impedance words of both `0xA3` variants.
3. Compute whole-body impedance from trunk + legs per frequency and publish it as
   `IMPEDANCE` (50 kHz) and `IMPEDANCE_LOW` (5 kHz).
4. Derive body composition with `StandardImpedanceLib` from the 50 kHz whole-body impedance,
   with sanity checks: publish weight/impedance only if the estimate is implausible, instead of
   clamping fake values.

Expected difference from Fitdays: with these captures `StandardImpedanceLib` estimates roughly
35–36 % body fat where Fitdays reports roughly 23–25 %. Both are estimates; the raw weight and
impedances match exactly. openScale shows estimates from standard BIA formulas, which can differ
from the vendor app's closed formulas (same situation as the Dr. Trust SSW532 support).

## Remaining open questions

1. Exact semantic of words A/B (trunk vs. total impedance) — whole-body impedance is computed
   from trunk + legs either way.
2. Meaning of the `0xA0`/`0xA1` status frames and the host `0xB0`/`0xB1` commands.
3. Frequency labels (assumed 5 kHz / 50 kHz from the Fitdays report).
4. Whether the second vendor service (`0x0024–0xFFFF`) carries history data worth reading.
