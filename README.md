# Lumi — your little light inside the phone ✨

A Siri-style voice assistant for Android (built for the Realme P4 Pro, works on Android 9+).

## What Lumi can do
**Works offline, instantly:** open any app · call or message contacts · WhatsApp a contact · set alarms & timers ·
flashlight on/off · volume up/down/mute · time, date, battery · play songs on YouTube or Spotify ·
navigate somewhere · web search · open camera · Wi-Fi / Bluetooth / internet panels ·
lock phone · screenshot · power menu · **power off and restart (asks "are you sure?" first)**.

**Wake word:** say **"Hey Lumi"** or **"Lumi, wake up"** and she answers "Yes?" and listens —
**even with the screen off or locked** once you download the free offline voice model (36 MB, one tap in settings).

**Full phone control:** turn Wi-Fi / Bluetooth / mobile data / hotspot / airplane mode / Do Not Disturb /
location / battery saver / auto-rotate / dark mode **on or off** · set brightness · **send SMS and WhatsApp
messages herself** (reads them back first; you say "yes") · **read your notifications and WhatsApp messages** ·
**read and explain whatever is on your screen** · **tap, scroll and type in any app** · do several steps
from one sentence ("turn on Wi-Fi and play lo-fi on YouTube").

**With the free Gemini key:** chat about anything — studies, coding, science, cooking, health basics —
with **live Google Search** for news, weather, cricket scores, prices and anything current. She understands
natural requests like "I'm off to bed, wake me at six" (turns into a real alarm).

**Music:** "Hey Lumi" … beep … "open Spotify and play Straight Up by Karan Aujla" · "play any song" ·
"pause" · "next song" · "previous" · "resume" · "what's this song?" — Spotify can even start while the phone
is locked, as long as you've opened Spotify at least once since the phone started (and notification access is on).

**Newspaper reader:** "Read today's Hindustan Times" → she reads the headlines and asks which one to read in full
("number 3" / "read all") · "Read the full Hindustan Times from the start" → full articles one after another ·
"News about cricket" · Works with Hindustan Times, Times of India, The Hindu, Indian Express, NDTV, India Today,
Economic Times, BBC, or just "read the news". **Share any article link to Lumi** (Share → Lumi) and she reads it
from the start. "Read this page aloud" reads whatever's on your screen word for word.
Tap the orb or say "Hey Lumi" to stop her reading.

**Sweet voice:** Lumi speaks with a natural young woman's voice from Google Gemini (same free key).
Choose her voice in settings → **Voice: Leda** (tap to hear the next one: Aoede, Kore, Zephyr, Achernar, Sulafat).
Long readings (newspapers, articles) use the phone's best female voice, so your free daily limit lasts.

**Personal memory:** "Lumi, remember my exam is on Monday" · "What do you remember?" · "Forget everything".

## Build & install (about 20 minutes the first time)
1. Install **Android Studio** on your PC: https://developer.android.com/studio
2. Unzip this folder. In Android Studio: **File → Open** → pick the `Lumi` folder. Wait for "Gradle sync" to finish
   (first time downloads a lot). If it offers to upgrade the Android Gradle Plugin, say yes.
3. On your phone: **Settings → About device → Version → tap "Build number" 7 times** to unlock Developer options.
   Then **Settings → Additional settings → Developer options → USB debugging: ON**.
4. Plug the phone into the PC, allow the "USB debugging" popup on the phone.
5. In Android Studio pick your phone at the top and press the green **▶ Run** button. Lumi installs and opens.
   (ColorOS may ask to "allow install via USB" — allow it.)

## First-time setup on the phone
1. Allow **microphone, contacts, phone** when Lumi asks.
2. Get a free brain key: go to https://aistudio.google.com → **Get API key** → copy it.
   Open Lumi → ⚙ settings (top right) → paste the key, type your name → Save.
3. **Phone control** (lock, screenshot, power off, restart): in settings tap "Turn on phone control" →
   find **Lumi** under Installed/Downloaded apps → turn it ON.
4. **Make it like Siri:** in settings tap "Make Lumi my default assistant" →
   **Digital assistant app → Lumi**. Then on ColorOS: **Settings → Additional settings → Power button →
   Press and hold power button → Voice assistant**. Now hold the power button and Lumi starts listening.
5. **Turn on "Hey Lumi":** settings → switch on **"Hey Lumi" wake word**, then tap
   **Download screen-off "Hey Lumi"** (needs Wi-Fi, once). Allow notifications. A small
   "Lumi is listening" notification stays while it's on. Keep **phone control** (step 3) ON too: Android only lets
   Lumi pop up from the background because of it.
6. **More powers** (all in Lumi's settings): **Let Lumi read notifications** → turn Lumi on ·
   **Let Lumi change brightness** → allow · allow **SMS** when asked so she can send texts herself.
   Don't want her to read messages back first? Switch off **"Read messages back before sending"**.
7. **Stop Realme from killing Lumi:** Settings → Apps → Lumi → Battery usage → allow background activity
   (and "Allow auto launch" if shown). Otherwise ColorOS may stop "Hey Lumi" after a while.

## Try saying
"Open YouTube" · "Call Mom" · "WhatsApp Rahul saying I'm on my way" · "Set an alarm for 6:30 am" ·
"Timer for 10 minutes" · "Flashlight on" · "Play Kesariya on Spotify" · "Navigate to Ranchi railway station" ·
"What's my battery?" · "Take a screenshot" · "Lock the phone" · "Restart my phone" → "Yes" ·
"Tell me a fun fact" · "Explain recursion simply" · "What's the weather in Ranchi?" ·
"Latest India cricket score" · "Remember my exam is on Monday" · "Hey Lumi, what time is it?" ·
"Turn off Wi-Fi" · "Hotspot on" · "Brightness 30" · "Read my WhatsApp messages" · "What's on my screen?" ·
"Explain this screen" · "Scroll down" · "Tap Subscribe" · "Type hello how are you" · "Text Mom saying reached home" → "Yes"

## Good to know
- Say "Hey Lumi", wait for the beep, then your command. On a noisy bus, earphones with a mic help a lot.
- Some news articles are behind a paywall or need a login; then Lumi reads the headline and summary instead.
- Screen-off "Hey Lumi" runs the offline voice model all the time, so expect a few percent extra battery per hour.
  Before you download the model, "Hey Lumi" uses Google's listening and only works with the screen on.
- On the lock screen Lumi can talk, answer and do phone switches. Opening other apps still needs you to unlock —
  Android keeps that rule so nobody else can use your phone through her.
- Quick Settings switches work by tapping the tile for you, so the tile must be in your Quick Settings panel.
- Power off/restart works by pressing the buttons in your phone's own power menu for you. If your ColorOS version
  shows the menu but doesn't switch off, tap the button yourself; that version needs a different press.
- Free Gemini keys have a per-minute limit; Lumi will tell you if you hit it.
- Change the AI model in settings if Google renames models (default `gemini-flash-latest` follows the newest Flash).

## Code map
- `MainActivity.kt` — screen, listening (speech-to-text), speaking (text-to-speech), settings
- `CommandProcessor.kt` — all the offline phone commands
- `Brain.kt` — Gemini AI chat, returns words + an optional phone command
- `LumiAccessibilityService.kt` — lock, screenshot, power menu, power off/restart
- `WakeWordService.kt` — "Hey Lumi" wake word (offline Vosk engine + Google fallback)
- `VoskModel.kt` — downloads the offline voice model
- `LumiNotificationListener.kt` — reads notifications aloud
- `News.kt` — newspaper feeds and full-article reading
