---
title: Sound and equalizer
description: The equalizer, crossfade, even volume, USB DACs, tuning, and what to check when something sounds off.
group: listen
order: 2
words: [eq, equaliser, bass, treble, crossfade, gapless, normalize, replaygain, volume, loud, quiet, dac, usb, bit-perfect, hi-res output, resample, 48khz, bluetooth, ldac, 432, tuning, pitch, headphones, loudness]
related: [lossless, player, play-on, fix]
---

## Use the equalizer

Tap **⋮ › Equalizer** in the player, or go to **Settings › Audio & Quality › Equalizer**.

- Drag the curve to shape the sound. There are ten bands, plus **Bass** and **Treble**.
- Start from a look: **Flat**, **Bass**, **Warm**, **Bright**, **Vocal** or **Quiet listening**.
- **Save as look** keeps your own, up to 12. Press and hold one to rename or delete it.
- **Hold to compare** plays the song without the equalizer at the same loudness.

The equalizer doesn't change what plays on a speaker you cast to.

## Blend one song into the next

Turn on **Settings › Playback › Crossfade** and choose 1 to 12 seconds. Skipping a song still cuts right away. With crossfade off, songs follow each other without a gap.

## Make the music louder

Open **Equalizer** in the player's menu. At the bottom of that sheet:

- **Volume boost** plays everything louder than your phone's highest volume. Songs that are already loud change less. Loud music can harm your hearing and small speakers, so go up slowly.
- **This song** makes only the playing song louder or quieter, and Stash remembers it.

## Make every song the same volume

Turn on **Loudness normalization** in **Settings › Audio & Quality**. Stash measures your library in the background, mostly while charging, so the effect grows over the first days.

## Get the most out of a USB DAC

Android usually converts everything to 48 kHz. With a USB DAC or a USB-C headphone adapter, you can avoid that in **Settings › Audio & Quality › Hi-Res output**:

- **Standard:** Android's own way, for everything that isn't USB.
- **Match USB DAC to each song:** your DAC switches to each song's sample rate. Needs Android 14, and your phone has to offer that rate.
- **Bit-perfect USB:** the untouched file, when your phone offers it. The equalizer, crossfade and normalization turn off, and the DAC sets the volume. **Turn the volume down before you start.**
- **Stash USB driver:** Stash plays to the DAC by itself at every rate the DAC has, whatever the phone offers. The equalizer keeps working. The first song starts very quiet, so turn it up with the volume keys. Android asks once whether Stash may use the DAC.

## It says "resampled" or "bit-perfect isn't offered"

Tap the quality line under the song's title to see the **signal path**: every step from the file to your ears, and what changes the sound. Many phones hide some of a DAC's sample rates. **Stash USB driver** goes around that.

## Can Bluetooth be bit-perfect?

No. Bluetooth always compresses the sound again. You can avoid one extra step by setting your headphones' sample rate to match the song in Android's developer options, and the signal path tells you when that helps.

## Tune music to 432 Hz

Go to **Settings › Audio & Quality › Tuning** and pick a pitch from 392 to 494 Hz. **432** is one tap. Stash measures the pitch each song was recorded in, so all of them land where you want, at the same speed. Bit-perfect turns off while tuning is on, and casting ignores it.

## My music gets quiet or stops when another app makes a sound

Choose what happens in **Settings › Playback › When another app plays sound**: **Lower Stash**, **Pause Stash** or **Keep playing**. Calls always pause the music.

## Unplugging headphones stops the music

That's on purpose, so it never plays out loud by accident. To have it start again when they're back, turn on **Settings › Playback › Resume when headphones reconnect**.

## The sound is noisy, crackles or has the wrong pitch

1. Install the newest version. Loud static on some Samsung phones is fixed there.
2. Set **Hi-Res output** to **Standard** and see if it stops.
3. Set **Tuning** back to **Standard**, and turn the equalizer off.
4. Still there? [Tell us](/wiki/support#report-a-bug), and say which song and which headphones.
