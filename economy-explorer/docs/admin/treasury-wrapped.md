---
title: Treasury Wrapped recaps
order: 26
description: Read every player's stored year-end recap, before or after players can see it.
---

# Treasury Wrapped recaps

Open **Admin → Treasury Wrapped** to read the recaps that `/treasury wrapped`
shows players. An operator stores them with `ops/wrapped`; players see them
only while the `treasury.wrapped` feature flag is on, but this page shows every
stored recap whatever the flag says. The page is read only: nothing on it
changes a recap, the flag or a player's "opened" mark.

## Permission

You need `wrapped.read`. The migration that adds it grants it to the `admin`
role only; grant it to other roles in **Admin → Roles**. A recap states one
player's income, spending and trading partners for the year, so grant it as
you would access to a player's private dashboard. The permission is about the
page only. It does not decide what a player sees of their own recap.

Each time you open the list or a recap, the audit log records it.

## The list

- **Edition** picks the calendar year. The newest is selected first.
- **Search** matches part of a player name in any case, or an exact UUID. A
  recap whose player has no name on record shows the name stored with the
  recap and cannot be found by name.
- The summary counts the edition's recaps: full and short (players with too few
  active days for the full story), recaps with written closing lines against the
  fixed ones, recaps opened in game, and how many players got each persona. It
  is refreshed every five minutes, so it can trail a build that has just run.
- Sort by name, when the recap was built, or when the player opened it. Click a
  row to read the recap.

## A recap

The screens appear as cards in the order players page through them, in the
colours the game uses: highlights blue, money green, muted text grey, strong
text bold. The persona is the title of the last screen. Under **Raw data** you
can open the stored figures (`facts`), the closing lines (`captions`) and the
stored recap document, to check a figure against what the card says.
