# Desktop apps

Wayland apps in the guest show beside the terminals. The app's main screen, the
[shell](#the-shell), is one strip of pages: every terminal and guest window, with
the launcher last. A window can also have an Android task of its own (a freeform
window in Android's desktop mode).

```nix
pocketnix.guest.gui = {
  enable = true;
  defaults = {size = "phone"; input = "touch";};
  appDefaults."org.gnome.Calculator".size = "compact"; # by desktop file id
};
environment.systemPackages = [pkgs.foot pkgs.gnome-calculator];
```

`gui.enable` runs the compositor and sets up what Wayland apps expect;
its description in [`nix/guest/options.nix`](../nix/guest/options.nix) says what it turns
on. The font set leaves out CJK: add `fonts.enableDefaultPackages` or your
own.

## Launching

- The launcher, the strip's last page, lists the `.desktop` files your system and
  user profiles already have. The overview has the last ones you opened, and searches
  them all.
- A tap on an app with an open window goes to that window. A long press has **New
  window**, the app's own actions and **Add to home screen**. With several hosts, the
  shortcut's long name has the app's, and its short one too where another host's shortcut
  is to the same app.
- The list and icons are cached, so the launcher and home screen icons work with the
  VM off. Tapping an app boots the VM. The launcher shows how far it is; a home
  screen icon shows a splash until the window opens. An app that the launcher has on its
  way waits while the VM is off, and opens after the next start. A splash that fails over
  the host rather than the app has **Open pocketnix**, which leads to the launcher.
- While `gui.enable` is off the launcher names it. A [managed
  guest](updates.md#a-managed-guest) has a button there to its switch instead.

## Where windows go

```mermaid
flowchart LR
  launcher[started from the launcher] --> front[a page at the strip's end, in front]
  overview[started from the overview] --> right[a page beside the one in the middle, in front]
  terminal[started in a terminal] --> beside[a page beside that terminal]
  other[started over ssh, a timer, D-Bus] --> last[a page at the strip's end]
```

- The launcher shows how far an app is that you started from the overview, too.
- A new window comes to the front if you're still waiting for it in the launcher, or
  are at the terminal or the app that opened it. Otherwise a dot in the bar marks its
  page.
- With pocketnix in the background, a notification opens the window. With several hosts it
  names the window's.
- **Pop out** in a window's menu gives it an Android task of its own, and **Move back to
  pocketnix** in that task's menu returns it.
- Dialogs draw inside their parent's window, never as Recents cards.
- Single-instance apps (Firefox, anything D-Bus-activated) open wherever their
  running process is.

## The shell

Terminals and guest windows are pages of one strip, and move, open and close the
same way.

- A swipe along the bar moves the strip. With Android's navigation buttons, one from the
  screen's left or right edge does too. The app hears nothing of such a swipe: a touch that
  begins at the edge reaches it a moment later, once it's clear that it isn't one. A slow
  swipe can still take the strip, and the app is then told that its touch was cancelled.
  **Swipe from the sides to change page** in Settings (the `shell.edges` knob), when off,
  leaves the edges to the app.
- With gesture navigation the edges are Android's Back, so Settings has no such row, and
  Android's own bar shows on every page without the full screen: it has no Back gesture
  while the bar is hidden.
- A drag up on the bar shrinks the page under the finger, into the overview, which has
  the pages side by side. Going sideways in the same drag moves the strip too. Letting
  go decides, by how far and how fast the finger went: the overview or the page, and
  which one. Until then nothing has happened, and going back takes it back. The
  overview's button lights up once letting go would open it; while you type, the bar's
  title says so instead.
- In the overview, a swipe or a flick up on a page closes it: a × on the page says when
  it has gone far enough. A tap on the × beside its name does too. A drag down, on the
  pages or on the bar, brings the page in the middle back to full size. The pages beside
  one that closed slide together.
- With several hosts connected, the overview stacks them: the one before and the one after
  show over and under the pages. A tap on one goes there, and so does a swipe up or down
  that begins beside the pages, on those rows or the room around them. A host that isn't
  connected isn't in the stack, unless it's the one you're on. Looking at a host in the
  overview connects nothing: a machine connects once you leave the overview on it, or open
  something there.
- The overview's button opens it too. In the overview the same button, now with two
  arrows, goes to the page you used before the one you came from, so pressing it twice
  goes back and forth between two pages. Looking around in the overview doesn't count
  as using a page, and neither does passing one on the way to another. A keyboard that was
  up when the overview opened comes back on a terminal.
- A tap on the bar's title lists all pages by name, in their order in the strip, with a
  dot at those that want attention and two arrows at the one you used before. The title has
  that one's name then: a second tap goes to it, so two taps go back and forth between two
  pages, while you type too. With several hosts connected, a row of host chips at the top
  switches hosts in one tap beside a button for the **Hosts** sheet. A tap in the list goes to a
  page, and its × closes the window as its menu does. Once terminals have ended, a line under
  the pages says how many, with **Start all again** and **Close ended**; one that lost its
  connection isn't among them, as its program may still run. **New terminal** and **Launcher**
  are at the bottom. The keyboard stays as it is; on a low screen the list covers the bar.
- A swipe down on the bar puts away what is open, once the finger lets go: the keyboard
  first, whose button lights up or whose title says so, then the overview, then a bar that was swiped in over
  the full screen.
- At those three points, the overview's, a page's × and the keyboard's, the phone also
  gives a tick, and another when the finger goes back. Android's setting for touch
  feedback turns it off.
- The launcher has the guest's name and state, with the buttons that start and stop
  it, or connect and disconnect a [remote machine](getting-started.md#a-remote-machine).
  With one host, a tap opens [its page](#a-hosts-page); with several hosts, a tap opens a host
  switcher menu, with that page, by the host's name, and **Hosts** at its end.
  On other pages the menu has the state. A VM that ran and whose agent is out of reach is
  **Not answering**; a machine is dialled again, so it's **Connecting** until that has taken too long.
- Banners, such as one about a VM that isn't answering, lie over the top of the page in
  front. A terminal makes room for one that stays more than a moment, so that it hides no
  text. The launcher has them among its own content.
- The menu leaves the keyboard open. While you type, **Hide keyboard** and **Overview** are
  at its top, for what a swipe down and one up on the bar do.
- While you type in a terminal or an app's window, the bar has keys in its buttons'
  place: Esc, Ctrl, Tab, the arrows and Enter. A button beside them turns to the rest of
  [`extraKeys`](configuration.md#terminal), unless the screen has room for all of them at
  once. A swipe along the bar, up or down can begin on a key too, but for the arrows' and
  one that repeats. A narrow screen has the page's number in the title's place, and two
  arrows there while the list is open.
- Over an app with the full screen, that bar comes and goes with the keyboard. It has a
  button that hides the keyboard where the title would be.
- The composer, which **Compose** in a terminal's menu opens, stands between the bar and
  the keyboard. It goes away and comes back with that, until its × closes it. It opens with
  the cursor in it. The bar's keys, Enter too, still go to the terminal.
- Back goes to the page you were at before, wherever that is in the strip, and then to
  the one before that. Each page counts once, so in the end Back leaves the app. The
  launcher doesn't count, nor does a page that you only passed or saw in the overview.
  Back never closes a window or reaches the app in it.
- After a switch to another host, by a notification too, Back from the page it brought you to
  returns to the host and the page you came from, once. Two presses on the overview's button,
  or two taps on the title, go back and forth between hosts in the same way while both are
  connected. A switch that can't be now says why.
- A notification that brings pocketnix to the front starts afresh: Back from what it
  opened leaves again. So does a restart of the app.
- Closing a terminal asks first while something runs in it. A shell that waits at its prompt
  with nothing in the background closes at once, and **Undo** over the bar brings it back for a
  few seconds, in its place and as it was. Whether one waits is the guest's to say, and it goes
  by the marks of [`terminal.shellIntegration`](options.md): without them, or an answer, you
  get the question. A terminal that lost its link asks as well: what runs in it may go on at
  the host, and ends with the close. One of the phone's VM doesn't once that stopped, which ended
  what ran in it.
- A terminal whose program exited stays, and says how under its text, beside **Start again**
  and **Close**. Enter closes it too. In one that lost its link, or whose VM stopped, Enter
  tries again, and starts or connects a host that is off. So does **Start again**, and the
  terminal then starts once the host is there.
- When the page in front closes, you are back where you were too, or on its neighbour if
  that was nowhere. In the overview it's always the neighbour.
- In the overview Back returns to the page you opened it from, wherever you have looked
  since, on another host too. A swipe down goes to the page in the middle.
- Android's Back button closes the keyboard first; its Back gesture leaves the keyboard
  as it is, but before Android 16 it closes the keyboard first too.
- A terminal that you left with the keyboard open for an app's window or the launcher has it
  again when you come back, whichever way but a close in the title's list, where it would move
  the rows. Between two terminals the keyboard stays as it is. One that you open yourself comes
  with the keyboard.
- An app with the full screen gets the edges too, without a wait. Back leaves the full
  screen. A swipe up from the bottom brings the bar, which has a button for that as well,
  and a touch on the app takes the bar away. While a screen reader such as TalkBack has the touches,
  the bar stays, and the app ends above it.
- On a hardware keyboard, Ctrl+Alt with a key moves the strip, switches host workspaces,
  opens the **Hosts** sheet, or takes the window in front to a [monitor](#on-a-monitor)
  or back instead of going to the guest; `ShellKeys` has the keys.
- The colours follow Android's light or dark setting, and so do most apps
  ([Phone state](configuration.md#phone-state)). A terminal keeps its own
  ([`theme.colors`](configuration.md#terminal)), and so do the apps of a remote machine.
- The order is kept for each guest over a restart of the app, but not over one of
  the guest.

## Size

- `phone` uses Android's density; `compact` and `desktop` shrink it.
- If a window's minimum size doesn't fit, the app lowers that window's scale,
  but not below the `desktop` factor. Some apps' minimum moves with the scale
  (Firefox's does), so the app waits for it to settle and then holds the scale
  until the window's size or preset changes (`FitHold`).
- Pinch zoom magnifies and pans without changing the app's layout.
- Changes made in the window menu override the module's defaults per app, until
  **Reset size and input** there.

## Input

| Mode | A touch becomes |
|---|---|
| `touch` (default) | Wayland touch. Zoom is a menu toggle. |
| `pointer` | tap clicks, long press right-clicks, two-finger drag scrolls |
| `trackpad` | a relative cursor |

An app that takes no touch gets `pointer` in place of `touch`, and the window menu shows it so.

- Mice, touchpads and hardware keyboards go through in every mode. A mouse's Back button
  over a window goes back in the app, not to the page before.
- A hardware keyboard's keys that are pressed with Ctrl, Alt or Meta skip the phone
  keyboard, which would keep some: with Ctrl+Space it switches Android's layout. The
  others go through it, as it may compose text of them (`KeysBeforeIme`).
- The phone keyboard opens when the app focuses a text field (text-input-v3,
  with autocorrect and voice typing). The keyboard button opens it anywhere;
  without a text field, typed text becomes key events.
- The bar's keys go to the app while the keyboard is open. A window in Android's own list of
  recent apps has them in a row over the keyboard.
- The guest's keyboard layout follows Android's hardware keyboard layout.
- Back is never sent to the app. In the strip it goes to the page you were at before
  ([The shell](#the-shell)), and a popped-out window goes to the back. Either leaves
  the full screen first.

## Window controls

- The bar along the bottom has the title (prefixed with a status dot and, where there's room,
  the host's name when several hosts are connected), a tick for each page of the strip, which only
  shows where you are, and buttons for the keyboard, the overview and the menu (⋮).
  While you type, keys stand in the first two's place ([The shell](#the-shell)).
- The menu has the entries of the page in front. Under a line follow a row with the
  host's name and state, which opens [its page](#a-hosts-page), **Hosts** (live status for
  every host, one-tap switching, and buttons to start, stop, connect and disconnect them) and
  **Settings**. In the overview and on the launcher the menu has those three alone.
- A popped-out window has a slim bar of its own: keyboard, title, and the window's
  menu, which has the same entries as on a page. With several hosts the title ends in its
  host's name, in Recents too.
- Fullscreen apps hide either bar until a swipe up from the bottom edge, and either then
  has **Exit full screen**. The shell's also comes with the keyboard, and has **Hide
  keyboard** instead while you type.
- In Android's own desktop mode, a popped-out window keeps Android's caption bar as well.
  Apps that accept server-side decorations get none drawn.
- The menu of a window [on a monitor](#on-a-monitor) leaves out the size, input and zoom, which are
  the phone's.

## A host's page

Everything about one host is on its page: its state, the buttons that start, stop, connect
or reboot it, why it failed, its console, **Details**, and its settings. The phone's VM also
has its [updates](updates.md), packages and checkpoint there. The page opens from the host's
row in ⋮, from its gear in **Hosts**, from the launcher's first line and from **Settings**,
which itself has what is about the app.

It works for a host behind another too, and acts on that one alone. **Go to** brings it to the
front; its console and its whole desktop do the same. What opens from the page has an arrow
back to it, and **Close** leaves for the page of the strip you were at.

## On a monitor

Plug in a monitor with a guest window's page in front, and a banner offers to show it there.
Once you've said **Not now**, or taken a window back to the phone, the banner waits for the
next time you plug one in. A window's menu has **Show on monitor** too, and Ctrl+Alt+M does
the same for the page in front. The window fills the monitor. Its page stays where it was in
the strip and becomes the window's trackpad and keyboard:

- One finger moves the cursor and a tap clicks. A long press right-clicks, or
  drags if you move after it. Two fingers scroll, and a two-finger tap
  right-clicks. The app's input mode doesn't matter here.
- The bar's keyboard button and the extra keys type into the window, and a text field in
  the app opens the phone keyboard too. Typing doesn't resize the window on the monitor.
- With Android's navigation buttons, a swipe from the screen's side moves the cursor, not the
  strip. With gesture navigation it's Android's Back, so begin a stroke away from the side. A
  swipe along the bar goes to another page, and Back to the one before.

You can use other pages, or leave pocketnix, and the window stays on the monitor. The page
list and the overview mark it. Removing pocketnix from Recents takes it off the monitor, as
does moving pocketnix itself there: Android ends what an app shows on a monitor with the app's
task. The window is then back on its page.

A hardware keyboard types where you last touched or clicked. A click on the monitor brings
its keys to the window there, whatever the phone shows, and a touch on the phone brings them
back. The shell's shortcuts work from both sides. Back on the monitor does nothing.

Android's status bar and taskbar are hidden on the monitor, but on Android 16 only while the
keys go there. With a mouse, its top or bottom edge brings them in over the window for a
moment. **Show Android's bars** in the window's menu keeps them, the window getting the room
that's left, and pocketnix remembers it. A full-screen window hides them all the same; full
screen there leaves the phone's screen as it is.

**Show on phone** in the menu, Ctrl+Alt+M or unplugging the monitor brings the window back to
its page, with its app still running. If the same monitor is back within a few seconds, as
with a loose cable, the window goes there again by itself, but only while pocketnix is on
the phone's screen. A popped-out window moves into the shell on its way to the monitor.

One window at a time shows on a monitor, and showing another sends the first back to its
page. A window the app opens meanwhile shows on the phone. When a program asks for the
attention of another window, a dot marks that one's page and the trackpad stays in front. For
several windows on the monitor, run a nested desktop (below): it's an ordinary window, so it
gives a whole desktop there.

Android sometimes refuses to show anything on a monitor for a moment, as it does just after
one was plugged in. pocketnix then tries a few more times before it says so.

The monitor's resolution sets how large the window draws. The app's size preset
and the zoom apply on the phone alone.

The compositor knows one display, so while a window is on a 60 Hz monitor, the
frame rate cap for windows nobody touches (`--animation-rate` in the
[GUI protocol](gui-protocol.md)) is off for the windows on the phone too.

## Full desktops

sway, labwc or Plasma can run nested as an ordinary client, in one window.

A guest whose `pocketnix.guest.gui.backends` has `video` can also show a whole
desktop as video in a page of the strip ([the video protocol](video-protocol.md)).
**Show desktop apps as** on [the host's page](#a-hosts-page) picks it on a guest that offers
both, once it has connected, and a guest with `video` alone uses it without asking.

**Whole desktop**, on that page, opens it, and that's when it starts, not
with the guest. Its apps start from its own bar, and a pinned app of such a guest opens the desktop.
Going to another page or losing the link leaves it running, costing no encoding
while it's out of view, and the app comes back to it. Closing it asks, then ends the
desktop and every app in it. One that couldn't start says why, with **Try again**.

Pointer and Trackpad work as they do for a window, and pinch zooms the picture.
The stream is half the view's size each side, scaled up, since decoding at the
view's own size costs a phone far more. Size presets set how large the desktop
draws. A keyboard resizes the desktop, unless it would leave too little of it.

## Limits

- Rendering is software in the guest unless `pocketnix.guest.gpu.enable`
  (experimental) gives Vulkan apps the phone's GPU. Their frames still
  reach Android as pixels, like any window's (through guest RAM where the
  app maps it, else over the stream), so it speeds up drawing, not the
  window updates; OpenGL stays software. On the GPU, a Vulkan app sometimes
  commits a stale frame, an earlier one again (motion jumps back), or one
  torn in one-row spans (seen with vkcube on a Pixel 8 Pro, in about a
  third of its frames): the frames are wrong as the app commits them,
  before pocketnix sees them. A likely cause, not confirmed on a phone:
  gfxstream flushes the host's caches at `vkQueueSubmit` only under its
  renderer feature `VulkanDisableCoherentMemoryAndEmulate`, which AVF leaves
  off unless the app asks for it in the VM's GPU config, and pocketnix
  doesn't ask.
- Sound is playback only: PipeWire's "Android" output, which the app plays.
  Debug builds can use AVF's virtio-snd instead, turned on from a scripted
  start (see [Development](development.md)), which costs the guest-RAM frames
  (see the [GUI protocol](gui-protocol.md)'s Guest RAM).
- No X11 apps yet.
- The clipboard crosses between Wayland apps and Android one MIME type per
  copy, and only the regular selection, not the primary one. Android hands
  its clipboard over on focus; for a [remote machine](getting-started.md#what-crosses-to-the-machine),
  this sharing is off until you enable it for that machine.
- The desktop of the `video` backend can't show on a monitor, nor can a
  terminal. A monitor with more pixels than the compositor takes in one buffer
  isn't offered.
