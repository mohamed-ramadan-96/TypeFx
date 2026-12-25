Changelogs:

4.9

- Arabic/RTL typing animation fix, final: letters keep their joined form, grow from their ink edge against the previous letter, and are drawn at the word's true kerned position. The smooth caret now also lands on the true kerned edge instead of bouncing back to the unkerned boundary. Diagnostic logging removed.

4.7

Fixed:

- The ra+alef gap, for real this time. Caret boundaries ignore kerning, so the whole word's glyphs sit shifted by the total kern (-5.6px for shukran at 50px text) from where the cell boundaries suggest. The animated copy was drawn at the boundary position, 5.6px left of the real letter. It now uses the word's true left edge (right boundary minus shaped advance) for the draw, the clip and the scale pivot.

4.6

Fixed:

- The test APKs built for 4.1-4.5 crashed on launch (ClassNotFoundException for the Application class): the manual packaging expanded .App/.MainActivity against the applicationId instead of the namespace. The module itself worked in hooked apps, only its own settings app would not open.

4.5

Fixed:

- The ra+alef gap that still opened while typing. Device logs showed the pair kerns by -5.6px at 50px text, and drawing the letter alone as a sub-run shifted it by that kerning. The animated copy now draws the whole word at its exact layout position, clipped to the letter's ink, so it cannot drift from where the real glyph sits.

4.4

Fixed:

- The ink-edge measurement added in 4.3 never actually ran: TextRunShaper takes a character count, not an end offset, so it returned empty glyphs and the animation kept scaling around the cell edge. The ra+alef gap should now stay constant while the letter grows.

4.3

Fixed:

- The gap that still opened between alef and ra while typing "shukran" and then shrank. The letter now grows from the right edge of its actual ink (measured from the shaped glyph) instead of the edge of its cell, which the alef overhangs.

4.2

Fixed:

- Arabic letters whose ink sits on the right of their cell (alef after ra in "shukran", for example) no longer drift away from the previous letter during the animation and stick back at the end. The animated copy now uses the exact cell the layout gave the letter, and RTL letters grow from their joining edge instead of the cell centre.

4.1

Fixed:

- Arabic and other RTL text now animates correctly. The animated letter used to be drawn alone, in its isolated form, on the wrong side of the caret, so it landed on top of the previous letter and jumped into place when the animation ended. Letters are now drawn with the word around them as shaping context (joined initial/medial/final forms), placed at their real position with their shaped width, in both normal text fields and Compose apps. Arabic ligatures such as lam-alef animate as one piece, combining marks (tashkeel) stay attached to their letter, and deletion particles burst from the correct side in RTL text. English and other LTR text are unchanged.

4.0

New:

- Redesigned app. A floating bottom bar with four pages (Effects, Apps, Diagnostics, More), a slowly drifting peach, pink and blue gradient behind every page, expanding effect cards (Typing, Trail, Particles, Caret) with their own on/off switches, and a live preview that replays as you move a slider. Sliders are now rounded pills with a gradient fill, one line per setting. Cards slide in, pages cross-fade, and switches, sliders and buttons give a small haptic tick. Everything calms down automatically if you turned animations off on your phone.

- One-tap styles. Subtle, Default, Bouncy and Chaos sit under the preview. The one you are on is highlighted, and if you changed settings yourself TypeFx asks before replacing them.

- Strength. A single slider (50% to 150%) that makes every effect calmer or stronger. At 100% nothing changes.

- Per-app switches. The Apps page lists every app you ticked in LSPosed with its real name and icon. Turn TypeFx off for just one app, or turn off only the Compose overlay (used by Instagram, Threads and similar apps). Changes apply within a second or two, no restart needed.

- Diagnostics page. A simple summary, then your apps grouped as needs attention, Working and Not opened yet. Tap an app for its full log with a Copy button. A Details fold holds device, LSPosed and root info. Reads each app's report with root, also when more than one copy of TypeFx is installed.

- More page. Presets (Subtle, Bouncy, Chaos, or save and load your own file), Reset to defaults, Check for updates, Report a bug and About.

- Update checker. TypeFx asks GitHub for the latest release at most every 12 hours (you can turn it off). A pill appears in the header when a newer version is out. New permission: INTERNET, used only for this.

- Report a bug. One tap copies your device info and hook report, then opens a new GitHub issue.

- Fail-safe. If TypeFx's hooks keep throwing errors inside an app, it switches itself off in that app until the app restarts, so a bug can't make an app laggy or unusable. Occasional errors don't trigger it.

- Edits anywhere in the text (Compose apps). Typing or deleting in the middle of a message, or in pasted text, now gets the typing animation and deletion particles, not only at the end.

- Whole-block delete. Cutting or deleting a block of text, including long multi-line messages, shows the deletion particles over the visible lines.

- More reliable hooks. If a newer Android or ROM changes a text-drawing method, TypeFx finds the closest matching version instead of losing the hook in that app. Diagnostics marks these as "alt signature".

- Lighter in the background. When you are not typing, text drawing in Compose apps takes a quick exit and costs almost nothing.

- Smoother interface. Pages change the moment you touch the bar, the highest refresh rate your screen supports (up to 120 Hz) is requested, and app names and icons are cached so the Apps page opens instantly.

- Dialogs are cards with centred buttons. The About page shows the TypeFx icon.

- Wider recommended scope: Facebook, Threads, Telegram, Viber, Chrome are now suggested in LSPosed.

Fixed:

- First letter after reopening an app now animates like the rest, instead of showing late or without its animation.

- Stray deletion bursts no longer appear in search bars when a list on the screen changes (for example a date changing in the Claude app) or when you send a message.

- Stray left-over letters after sending a message are gone.

- Placement in tall, scrolling text boxes and long search bars. Particles and letters no longer jump to the top of the box, to the wrong line or to a doubled spot when the text wraps. The keyboard's caret report is only used when it matches the text, with the last good position as a fallback.

- Letters that join (fi, fl, ff) animate correctly instead of doubling.

- Fast typing and erasing no longer leaves a stray letter behind or a glitchy burst.

- Keyboard suggestions and autocorrect: tapping a suggestion no longer leaves a doubled or missing letter for a moment.

- Fast deleting no longer skips particles when the keyboard's caret report lags a letter behind.

- Diagnostics stuck on "Waiting for data" in some installs is fixed.

- Sliders no longer steal your scroll. Starting a scroll on a slider scrolls the page. A sideways drag moves the slider.