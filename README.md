# RoboDuck

Send a picture from one Android phone to another using sound only. Two modes,
switched with the chip at the top right:

- **Quick:** the picture is shrunk to 1.2 KB and turned into cute R2-D2 style
  chirps; about 1.5 minutes per picture.
- **Original:** the exact original file, byte for byte (checked with SHA-256),
  with any missed parts resent automatically; about 14-22 minutes per MB.

![RoboDuck screens, light mode: ready, sending, receiving, received, Auto clean-up](docs/screens-light.jpg)
![The same screens in dark mode](docs/screens-dark.jpg)

*Screenshots from the Android emulator check (Pixel 6, Android 14).*

## Install

On each phone, open
`https://github.com/karthiksreenivasanp/robo-duck-image/releases/latest/download/RoboDuck.apk`,
download it, open it and allow "install unknown apps" when asked.

Requires Android 10 or newer.

## Use

1. On the receiving phone, tap **Receive**. Allow the microphone.
2. On the sending phone, tap **Send** and pick a picture.
3. Hold the phones 10-50 cm apart. A transfer takes about 1.5 minutes; the
   screen shows the time left.
4. The receiver shows each note it hears as a little pixel swoop and the
   picture building up from the top. It is saved to `Pictures/RoboDuck` (JPG).
5. If a few parts were missed (someone talked loudly, say), the receiver keeps
   listening: send the same picture again and only the gaps get filled.
6. After a picture arrives, the picture tools appear:
   **Auto**, **Sharpen**, **Smooth**, **Contrast**, **Denoise**, **Undo**,
   **Original** and **Save** (saves the edited copy as `..._edit.jpg`).

## Original mode (exact file)

1. Tap the chip at the top right until it says **Original** (on both phones).
2. Receiving phone: **Receive**. Sending phone: **Send**, then pick the picture.
   Both phones need the microphone: the receiver talks back to say which parts
   it is missing.
3. Put the phones 10-30 cm apart in a quiet room and leave them still. The
   sender opens with an R2-D2 "hello", the receiver answers with a "bwee?", and
   then it sounds like soft hiss in bursts, with short pauses while the phones
   compare notes.
4. The receiver shows the picture building up from the top. When every part is
   in and the SHA-256 matches, it saves the file under its own name in
   `Pictures/RoboDuck`, and the sender plays a happy R2-D2 "done".

Speed (the receiver picks it from a test burst, and adjusts it after every batch):

| Speed | Used when | Per MB |
|---|---|---|
| fast (8 phase steps, code rate 3/4) | quiet, phones close | about 14 min |
| medium (4 phase steps, rate 3/4) | normal room | about 17 min |
| steady (4 phase steps, rate 1/2) | noisy or echoey | about 22 min |

Sound has a hard ceiling here: phone speakers and microphones pass roughly
1-10 kHz cleanly, and room echo smears fast symbols, so a 1 MB file in a minute
(130 kbps) is not possible between two phones over the air. Files up to 16 MB.

## Picture tools (ImageJ)

ImageJ itself is a desktop program and cannot run on Android, so its filter
code is ported in `enhance/ImageJ.kt` (ImageJ is public domain). Each filter
was checked against the original ImageJ and gives the same pixels:

| Button | ImageJ command |
|---|---|
| Sharpen | Process > Filters > Unsharp Mask (radius 2, weight 0.6) |
| Smooth | Process > Filters > Gaussian Blur (sigma 1.5) |
| Contrast | Process > Enhance Contrast (0.35% saturated) |
| Denoise | Process > Noise > Remove Outliers + Process > Filters > Median |
| (all) | Image > Scale, bicubic, 4x before editing |

**Auto** combines Remove Outliers, bicubic scaling and Unsharp Mask with this
app's own JPEG deblocking and edge-preserving smoothing, and a gentler contrast
stretch. The tools make a picture look clearer; they cannot add detail that was
never sent.

## How it works

- **Picture:** shrunk and saved as WebP (about 25% smaller than JPEG at the
  same quality). The app tries several sizes, each at the best quality that
  fits 1.2 KB, and keeps the one that looks most like the original (SSIM).
  The receiver gets exactly that picture and saves it as a JPG.
- **Sound:** modelled on measurements of R2-D2's chatter (pitch mostly
  0.8-3.6 kHz, warbling 20-30 times a second, faint overtones, short sentences
  with ~80 ms gaps, sentences that rise like questions or fall like sighs).
  Each note is a 35 ms "wee-oo" warble between 1.0 and 3.6 kHz with faint 2nd
  and 3rd overtones, starting at one of 128 points of the warble (7 bits per
  note, chirp spread spectrum). Notes are joined by 2 ms pitch glides, so
  sentences are smooth and click-free; each sentence follows a slow melodic
  shape (rise, fall, arch, dip) that the receiver knows in advance, and ends
  with a 75-100 ms gap. The opening and closing are R2-style beep runs, glides
  and swoops.
- **Staying in step:** every phrase opens with the same note; the receiver
  re-locks on it (taking the earliest sharp match, and ignoring matches that
  don't stand out from noise), and tracks clock drift between the phones.
- **Repairs:** Reed-Solomon RS(127,99) over GF(128). Blocks go out 4 at a time,
  interleaved note by note but in picture order, so a burst of noise is spread
  thin and the picture still builds from the top. Unsure notes (much weaker
  than usual, or right after an audio skip) are treated as erasures. A CRC32
  checks the result; if a block is still missing, the receiver keeps the good
  blocks and fills the gaps from the next send of the same picture.

Original mode (`lossless/`):

- **Modem:** OFDM, 833 tones from 1 to 10 kHz, each carrying 2 or 3 bits per
  116 ms symbol as a change of phase from the previous symbol (no equaliser
  needed). A 23 ms guard per symbol absorbs room echoes. Each frame opens with
  a 46 ms chirp that the receiver finds with a matched filter, then a reference
  and a "what kind of frame" symbol.
- **Clock drift:** the two phones' sample clocks differ (up to ~300 ppm); the
  receiver measures it from the tilt of the tones' phases and reads each
  symbol on a corrected, resampled grid.
- **Errors:** K=7 convolutional code (rate 1/2 or 3/4) with soft-decision
  Viterbi, bits spread across tones and symbols, CRC32 per 2 KB frame.
- **Resending:** the sender sends a batch, asks what arrived, and resends only
  the missing parts (selective repeat). Whole file checked with SHA-256.

Code: `app/src/main/java/com/roboduck/image/modem` (Quick) and `lossless`
(Original) are plain Kotlin with no Android dependencies; the rest is the
screen and audio.

## Checks

- Simulations (noise, rooms with long echo, clock drift, audio skips, loud
  bursts, false alarms) run on a computer against the modem code. For Original
  mode, whole two-phone transfers are simulated too (up to 1 MB, with noise
  bursts, audio skips, a receiver that goes deaf for 25 s, clock drift); every
  one ended in a byte-identical file.
- `app/src/androidTest/.../DeviceCheck.kt` runs on an Android emulator on every
  push (`.github/workflows/device-check.yml`): Android's own WebP encoder and
  partial decoder, a full sound round trip on the device, an Original-mode
  transfer of a real photo checked byte for byte, the ImageJ tools,
  speaker and microphone start-up, and screenshots in light and dark mode. The
  report and screenshots are published as the `device-check` release.

## Build

GitHub Actions builds `RoboDuck.apk` on every push to `main` and publishes it as
the `latest` release. To build locally, open the folder in Android Studio.
