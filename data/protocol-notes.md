# Healthkeep 280 / `healthkeep.smart_scale` — protocol knowledge

Working notes for the Healthkeep smart scale support in openScale. Sources: openScale debug
logs, Fitdays (vendor app) report screenshots, the checked-in HCI capture `../btsnoop_hci.log`,
and the current `HealthKeep280Handler` / `StandardImpedanceLib` implementations.

## Source material in this folder

| File | Content |
|---|---|
| `openscale_session_0800.txt` | openScale 3.1.5 debug log, 2027-01-01 08:00–08:02, one full weigh-in (99.01 kg) |
| `openscale_session_1505.txt` | openScale log header only, 2027-01-01 15:05, Bluetooth developer mode enabled |
| `fitdays_17379.jpg` | Fitdays report, Male / 32 / 185 cm, 2027-01-01 15:08:47 |
| `fitdays_17380.jpg` / `fitdays_17381.jpg` | Further Fitdays reports, 15:10 / 15:11 (OCR unclear, verify against HCI capture) |
| `../btsnoop_hci.log` | HCI snoop capture (btsnoop v1, datalink 1002 = HCI UART H4), 448139 bytes, 9834 packets: 1417 HCI commands, 3440 HCI events, 4977 ACL data packets. Decoding pending on the feature branch. |

Privacy note: the logs contain the scale's Bluetooth MAC address and personal health data.
Keep the repository private or anonymise before publishing.

## Transport (from the openScale log and handler source)

BLE GATT, service `0xFFB0`:

| Characteristic | Direction | Used for |
|---|---|---|
| `0xFFB1` | write | profile / command, 8 bytes |
| `0xFFB2` | notify | live weight frames (`0xA2`) |
| `0xFFB3` | indicate | status frames (`0xA1`) and final measurement (`0xA3`) |

Profile write, verified against the log (`AC 02 FB 01 12 B9 CC 41`):

```
AC 02 FB <sex: 01=male, 02=female> <age> <height cm> CC <checksum>
checksum = sum of bytes 0..6, & 0xFF   (0xAC+0x02+0xFB+0x01+0x12+0xB9+0xCC = 0x41)
```

The openScale log shows the app sending sex=male, age=18, height=185, while the Fitdays
profile is Male / 32 / 185 cm — the openScale profile age was wrong.

## Frame structure (current hypothesis, being verified against the HCI capture)

All frames are 20-byte BLE PDUs. Byte 0 is a rolling counter, byte 1 appears to be the
**payload length counted from the command byte at index 3**:

| Frame | byte 1 | bytes 3 .. 3+len-1 | Check |
|---|---|---|---|
| live `A2` | `07` | `A2 01 19 01 81 B4 00` = 7 bytes | fits exactly |
| status `A1` | `0A` | `A1 33 31 02 23 00 19 01 0A 19` = 10 bytes | fits exactly |
| final `A3` (test capture in `HealthKeep280HandlerTest`) | `08` | `A3 00 01 C6 B0 44 01 65` = 8 bytes | fits exactly |
| final `A3` (user capture 08:02) | `1A` = 26 | only 17 bytes present in the PDU | **9 bytes missing** |

So the final measurement message is 26 bytes from the command byte, i.e. a 29-byte frame that
does not fit into one 20-byte indication. The openScale log contains only the first PDU and no
continuation, and the handler disconnects immediately after publishing. The HCI capture should
show whether a continuation indication exists.

Known fields (offsets within the 20-byte PDU):

| Field | Live `A2` | Final `A3` |
|---|---|---|
| command | byte 3 = `A2` | byte 3 = `A3` |
| status | byte 4 (`01`/`02` = weighing, `03` = stable) | byte 4 = `19` |
| constant `0x19` | byte 5 | byte 4 |
| weight, BE 24-bit grams | bytes 6..8 | bytes 5..7 |
| heart rate | – | byte 8 (0 = not measured) |
| impedance (as currently parsed) | – | bytes 9..10, BE 16-bit |
| additional data | bytes 9..18 mostly zero | bytes 11..18 = four BE16 words, byte 19 unknown |

Reference captures:

- Test capture (`HealthKeep280HandlerTest`): `CF 08 00 A3 00 01 C6 B0 44 01 65 … 04`
  → 116.40 kg, 68 bpm, 357 Ohm, byte 1 = 8 (complete message).
- User capture 08:02: `00 1A 00 A3 19 01 82 C2 00 00 73 09 C4 08 C0 08 F7 08 C5 15`
  → 99.01 kg, HR 0, bytes 9..10 = `00 73` = 115, bytes 11..18 = `09 C4 08 C0 08 F7 08 C5`
  = 2500 / 2240 / 2295 / 2245 (possibly 250.0 / 224.0 / 229.5 / 224.5 Ohm in 0.1 Ohm units),
  byte 19 = `15`.

## Why body composition is missing

`HealthKeep280Handler` derives fat/water/muscle/bone with `StandardImpedanceLib` from the
impedance at bytes 9..10. That library (Sun et al. 2003 / Janssen et al.) expects roughly
500 ± 100 Ohm total impedance for a ~180 cm person and explicitly warns against outliers.

Reproduced with the 08:02 values (male, 185 cm, 99.01 kg, 115 Ohm):

| Value | Raw | Published after clamp |
|---|---|---|
| fat-free mass | 210.8 kg (> body weight) | – |
| body fat | -112.9 % | 0 / dropped |
| water | 153.7 % | **80.0** (matches log) |
| muscle | 128.3 % | 99 / dropped |
| bone | 12.0 kg | **10.0** (matches log) |

The `water=80.0` and `bone=10.0` in the log are therefore clamp artefacts, not measurements.
With a plausible 500 Ohm the same person yields ~29.7 % fat, ~50.1 % water, ~34.6 % muscle,
~3.96 kg bone.

Fitdays shows segmental impedances around 196–257 Ohm (two frequencies, five segments) and a
plausible total result (e.g. 22.7 kg fat mass, 22.8 % body fat at ~100 kg in `fitdays_17379.jpg`).
The scale itself computes results; openScale currently ignores everything except weight/HR/one
impedance word.

## Open questions for the HCI decode

1. Does a continuation indication carry the remaining 9 bytes of the `A3` message?
2. Which bytes carry the segmental impedances, and in which unit (Ohm vs 0.1 Ohm)?
3. What are the `A1` status frame fields (`33 31`, `02 23`, …)?
4. Is byte 19 a checksum? Which algorithm (sum8 / XOR / CRC-8)?
5. Do all indications arrive, or does the scale also use other characteristics not subscribed
   to by the handler?
6. Can openScale simply publish the scale's own body-composition values instead of deriving
   them with `StandardImpedanceLib`?
