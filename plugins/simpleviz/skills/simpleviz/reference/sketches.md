# Sketches in nodes

A node with `:sketch` shows a small drawing above its name. The user
opens it in the page (double click, or `a s` with the node selected) and
moves, resizes and adds objects; you can write it in the file just as
well. Use one for what boxes and edges can't say: a screen layout, an
icon, a floor plan, a shape with notes.

```clojure
{:nodes {:login {:name "Login page"
                 :sketch-size [240 180]
                 :sync "img/login.png"
                 :sketch [{:shape :rect :at [20 20] :size [360 260]}
                          {:shape :rect :at [60 60] :size [280 40] :text "User name"}
                          {:shape :ellipse :at [140 200] :size [120 50] :text "Log in" :color "#1971c2" :fill true}
                          {:shape :arrow :from [200 110] :to [200 190]}
                          {:shape :text :at [30 30] :text "v2" :font-size 12}
                          {:shape :image :src "img/logo.svg" :at [320 30] :size [40 40]}
                          {:shape :pen :points [[70 250] [90 240] [110 252]]}]}}}
```

## The page

- Coordinates are page units, x to the right and y down, whatever the
  size in pixels: the longer side of the page is 400. `:sketch-size
  [240 180]` makes a page of 400 × 300, `[64 64]` one of 400 × 400,
  `[180 240]` one of 300 × 400.
- `:sketch-size [width height]` is the pixels it takes in the node, whole
  numbers from 8 to 1920, `[240 180]` without one. The page offers 16,
  32, 64, 128, 256, 512 and 768 squares and 128×64, 160×120, 240×180,
  320×180, 400×300, 640×480, 1024×768, 1366×768, 180×240, 768×1024,
  and upright 9:16 ones: 180×320, 360×640, 768×1366.
- What sticks out of the page is cut off. Later objects cover earlier.
- Lines are 2 units wide, but never under a pixel: at 16 × 16 a line is
  25 units wide, so draw icons with few, large shapes and no text.

## Objects

| `:shape` | needs | may have |
|---|---|---|
| `:rect` `:ellipse` | `:at [x y]` (top left) `:size [w h]` | `:text` (centered, wrapped) `:font-size` `:color` `:fill true` (a light tint) |
| `:text` | `:at [x y]` `:text "…"` (`\n` breaks a line) | `:font-size` (14) `:color` |
| `:line` `:arrow` | `:from [x y]` `:to [x y]` | `:color` |
| `:pen` | `:points [[x y] …]`, two or more | `:color` |
| `:image` | `:src "img/x.png"` (as a node's `:image`) `:at` `:size` | |

Without a `:color` an object takes the theme's text color, readable on
light and dark. A `:color` is one like `"#1971c2"`, not a name.

`simpleviz check` names objects that can't be drawn: `node "login":
:sketch object 2: :size must be …`.

## `:sync`: the sketch as a picture file

`:sync "img/login.png"` (or `.svg`) beside `:sketch` has the sketch
written to that file, at exactly `:sketch-size`, with no background. An
md page (`![login](img/login.png)`), another node's `:image` or your
code can then use it.

- The page in the browser draws it: the file follows your edits only
  while the graph is open there. Without a browser, nothing is written,
  and `simpleviz export` doesn't write it either.
- A file that is there already and wasn't written by `:sync` is never
  overwritten; that is a warning. Two nodes can't sync to the same file,
  and a fork served on its own doesn't write its original's.
- Never edit the synced file: the next change of the sketch replaces it.
- The file holds the graph as written, not a step's sketch. A comparison
  syncs nothing.
- The page rewrites the whole `:sketch` on a change: comments inside it are
  lost. Put them above the node.
- Lock the graph file before you edit its `:sketch` while a server runs,
  as for any edit.
