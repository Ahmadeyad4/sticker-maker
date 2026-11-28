# Sticker Maker

Android app (Kotlin + Jetpack Compose) that builds WhatsApp sticker packs
from your images and adds them to WhatsApp.

## Features
- Static packs: any image becomes a 512x512 WebP under 100KB (auto quality loop)
- Tray icon (96x96 PNG) generated automatically
- Adds the pack through WhatsApp's official ContentProvider + Intent contract
- Animated packs: UI is ready, but you must plug in an encoder (below)
- Download stickers to the phone (Home > "Download stickers to the phone"):
  - Telegram: paste a pack link, the whole pack is saved to Pictures/Sticker Maker (WebP or PNG; video stickers as WebM; TGS as animated WebP)
  - WhatsApp: WhatsApp has no pack download, so the app copies the stickers WhatsApp already keeps on the phone (pick the "WhatsApp Stickers" folder once)
  - Packs made in the app: "My packs" > "Save to phone"
- Edit a pack later: "My packs" > "Edit pack" adds or removes stickers (3 to 30, same kind) and bumps the pack version so WhatsApp reloads it
- Guided Telegram bot setup: step-by-step screen with an "Open @BotFather" button, paste-token-from-clipboard, token format check, and an "Open my bot" button; the import and download screens link straight to it
- Downloads run in a foreground service: they keep going with the app closed, show a progress notification with a Cancel button, and the screen picks the progress up again when re-opened
- Trim bar for videos/GIFs: one range bar with start/end handles over a filmstrip, plus a live looping preview of the selected part before cutting

## Run
1. Open the folder in Android Studio (it generates the Gradle wrapper).
2. Run on a real device with WhatsApp installed.

## WhatsApp rules
- 3 to 30 stickers per pack
- A pack is either all static or all animated (no mixing)
- Static: 512x512 WebP, <= 100KB. Animated: 512x512 animated WebP, <= 500KB, <= 10s
- Tray icon: 96x96, <= 50KB

## Animated stickers
Android has no animated WebP encoder built in. Implement `AnimatedEncoder`
with FFmpeg (use a maintained FFmpeg Android build; the original ffmpeg-kit
was retired) and register it:

    StickerConverter.animatedEncoder = MyFfmpegEncoder()

Command to run inside your encoder:

    ffmpeg -i in.mp4 -t 10 -vf "fps=15,scale=512:512:force_original_aspect_ratio=decrease,pad=512:512:(ow-iw)/2:(oh-ih)/2:color=0x00000000" -loop 0 -c:v libwebp -quality 50 out.webp

If the output exceeds 500KB, retry with lower `-quality` or `fps`.
The tray icon for animated packs must be a still image (extract one frame).

## Structure
    app/src/main/java/com/example/stickermaker/
      MainActivity.kt            UI + add-to-WhatsApp intent
      StickerConverter.kt        image conversion + AnimatedEncoder hook
      StickerContentProvider.kt  WhatsApp contract
      StickerStore.kt            pack storage
      Trim.kt                    trim range bar + live preview
      Download.kt                save stickers to the phone (Telegram / WhatsApp / own packs)
