# Nuo for Windows

The calendar, the notes and Markdown docs, on a computer, and chats with Nuo
about them. No finances or health: a computer is paired for these alone, and
the server refuses it the rest.

A chat started here has the calendar, the notes, the docs (to read), and those of
Nuo's memories and skills you switched on for computers on the phone. It stays that way.
It opens beside any page (Ctrl+3), on every computer you paired, and on
the phone, where it's listed with the others. The phone's own chats never
show here.

## Stack

Kotlin and Compose Multiplatform. The calendar, the notes, the sync and editor
of the docs, and how chats work are the phone's own code, compiled from
`../android` (see `shared` in `build.gradle.kts`), so a
change there shows up in both. Android calls that code makes are answered by
the stand-ins in `src/main/kotlin/shims`. What's here is the window, the
sidebar and pages laid out for a wide screen, and pairing and locking.

## Install

Every release (`build-<n>`) has the installer, `nuo-<n>.msi`, beside the phone's
APK. CI (`.github/workflows/build.yml`) also builds it on every push that touches an app and
attaches it to the run as `nuo-windows`. It installs for your user only, with
no administrator, and a newer one installs over it. It isn't signed, so Windows
asks before running it.

Each time it starts, Nuo looks for a newer build on GitHub. If there is one, a
card in the corner offers it: nothing is downloaded or installed until you press
Update. It then closes, installs it and opens again. Every release counts, whichever
app it was made for, as the computer's version is the build number.

Then, on the phone: settings, Computers, and ask for a code. The computer has
to reach the server, so it needs to be on the same tailnet. Calls to it use post-quantum
TLS (doc 02), with nothing to set up.

## What's kept on the computer

- `%LOCALAPPDATA%\NuoDesktop` has a copy of the calendar, notes and docs, and the
  changes not sent yet, sealed under a random key made on this computer.
  The passphrase and the server's master key never come to it.
- Chats aren't kept here: they are read from the server each time, and are gone
  from memory when it locks.
- Windows Hello guards that key, or the Windows sign-in if you choose so. Hello
  only has RSA, which a quantum computer would break, so what it wraps is wrapped
  again by the Windows sign-in (AES; on a computer in a company's domain,
  Windows keeps a spare of that under RSA too). If an administrator resets your Windows
  password (changing it yourself is fine), pair again.
- Opening the app unlocks it right away, once Windows Hello has its answer. The
  Windows sign-in asks nothing.
- It locks with Windows, when the computer sleeps, after a while without the
  mouse or a key (settings), and with Ctrl+L. A note being written is kept,
  unless it's too long or the disk is full; an event form not saved yet isn't.
- Docs you share are the exception: see below.
- Removed on the phone, it deletes all this the next time it reaches the server.
- The window is left out of screenshots and shared screens, unless you turn
  that off.

## Docs

Markdown files in folders, with pictures and other files, for anything too long
for the wall. The text is Markdown, but looks as it reads: only the paragraph the
caret is in shows its marks (a table, or a stretch of code, shows all of its own).
Read shows the page with nothing to change but its boxes. Settings lists the shortcuts.

- They're sealed like everything else. "Export this doc" and "Export all docs" save them as
  plain `.md` files with their attachments beside them.
- "Share on this computer" also keeps a doc as a real `.md` in `Nuo docs`,
  in your user folder, where any program can read it. A change made on
  either side reaches the other: the file's when Nuo is open and unlocked. If both
  changed, both are kept. Deleting the file only stops sharing the doc,
  and a new `.md` put there becomes a doc.
  Its folders there are the app's own. Sharing is set on each computer.
- A folder can be shared as a whole, with what's put in it later; what's moved out
  of it stops being a file. A doc or a folder in it can be left out.
- Right-click a folder or a doc in the sidebar to share, export, rename, move or bin it.
  Drag a doc or a folder to another folder to move it there, or to the word Folders to have it in none.
- A file can be up to 20 MB, and a doc up to a million characters. Past 40,000,
  bold, links and the like inside a line stay as they're typed while writing, to keep
  that quick; headings, lists, tables and Read are as always.
- The phone reads and writes them too. In the chat, Nuo can find and read them, but
  not change them. It opens a long one by its headings,
  a section at a time.

Notes can track a parcel as on the phone. Lookups go through the server; the
notification that one moved goes to the phone only.

## Work on it

```bash
./gradlew run --args=--demo   # made-up data, no server; also runs on Linux and macOS
./gradlew test                # pictures of every page land in build/shots
./gradlew packageMsi          # on Windows
```

`NUO_HOME` puts its files in another folder. With `NUO_E2E_URL` set to a
nuo-server that's never been set up, the tests also pair with it, lock, and get
removed.
