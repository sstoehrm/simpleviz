# Guide

The details the [README](https://github.com/sstoehrm/simpleviz#readme) and the feature docs leave out. In the page, `?` opens a short version.

## Data format

The [Diagrams](diagrams.md#data-format) example shows every attribute simpleviz reads.

- Identifiers may be keywords or strings.
- `:name` defaults to the key. `:type` colors a node's name or a box (boxes
  have their own palette), and a type keeps its color across restarts and
  edits. `"component"` is always blue, so it stands apart from `"service"`. Any other attribute shows only in the inspector.
- A node of `:type "database"` (in any case) is drawn as the database
  symbol, a cylinder.
- `:text` on a node or box shows inside it: under a node's name and type,
  under a box's header (not while the box is collapsed). On an edge it shows
  under the label, or as the label when the edge has no name or type. A string breaks at
  `\n`; a vector of strings gives one line each. Lines wrap at about 220 px,
  and the element grows to fit.
- `:highlight true` on a node, box or edge draws a thin ring round it in the
  theme's accent color, to point at it — in a step, it fades in and out
  with the step's animation. `false`, or none, draws it as usual; any
  other value warns and is ignored.
- `:state` — `:new`, `:in-progress`, `:blocked` or `:done` — puts a mark on
  the node's top-right corner: grey disc, blue half disc, red square, green
  disc with a check. Any other value is an ordinary attribute.
- `:ref` links the element to another graph file (see
  [Following refs](#following-refs)). A node with a ref gets a double border.
  A `:ref` to a video plays it, and `:image` shows a picture in a node (see
  [Pictures and videos](#pictures-and-videos)). `:sketch` is a drawing in
  the node (see [Sketches](#sketches)).
- `:md-ref` names a markdown doc that describes a node or box (a spec, an
  ADR, notes), as a path relative to the file, `.md` only. It draws a
  dotted border, and "open md" (`f m`) edits the doc (see
  [Editing docs](#editing-docs)).
- `:pair` links a node or box to the same thing in another graph file
  (see [Pairs](#pairs)). A paired element gets a ⇄ mark.
- `:pos [col row]` places a node or box by hand, on a grid of 20 px
  cells — a nested one counted inside its box (see
  [Manual layout](#manual-layout)). The page writes it when you drag.
- `:theme` at the top level sets the graph's colors (see [Themes](#themes)).
- `:steps` at the top level lists states of the graph, each a change of
  the one before (see [Steps](#steps)).
- An edge's key is its endpoints, nodes or boxes, in left/right order.
  Writing both `[:a :b]` and `[:b :a]` warns "same connection". An edge
  between a box and its own content, or a box and itself, is skipped with a
  warning. A name that is both a node and a box resolves to the node.
- The pre-v2 vector forms (`:edges [{:nodes [..] ..}]`,
  `:boxes [{:name ".." ..}]`) still render but can't be edited in the page.

Validation runs server-side with [malli](https://github.com/metosin/malli).
Invalid references, duplicate box memberships and containment cycles skip the
element and explain why in a warning banner. A parse error shows an error
banner and keeps the last good render. Graphs with 500+ nodes open with all
top-level boxes collapsed.

## Themes

A graph file can set its own colors with a top-level `:theme`: either the
name of a built-in theme or a map of changes on top of one.

    {:theme :nord
     :nodes {:api {:type "service"}}}

    {:theme {:base :nord          ; the theme to start from (default :light)
             :bg "#fdf6e3"        ; then any theme key
             :accent "#b58900"}
     :nodes {:api {:type "service"}}}

The file's theme carries into PNG and SVG exports. A comparison shows the
new file's theme.

The theme menu at the top of the page picks your theme for every graph
without `:theme`. It's kept in `~/.simpleviz/prefs.edn`, not in any graph
file, so every page and every run of `simpleviz` shows it, and
"default" follows the operating system's light or dark setting. A file's
`:theme` wins over it: the menu then shows the file's theme, marked
"(file)", and is disabled; change that theme in the file.

Built-in themes: `light` and `dark` (the two the OS setting picks from),
`print` (white, greys, no box fills), `high-contrast`, `blueprint`, `paper`,
`solarized-light`, `solarized-dark`, `nord`, `dracula`, `carbonfox`,
`one-dark`, `tabak-light` and `tabak-dark`.

| Group | Keys |
|---|---|
| page | `:bg :panel :panel-border :panel-divider :text :text-strong :text-muted :text-dim :hover :hover-plain :accent :on-accent :shadow` |
| canvas | `:node-fill :node-stroke :edge :arrow :sub` (the `(type)` line) `:label` (edge labels) `:btn-fill` (box header button) |
| compare | `:diff-added :diff-modified :diff-removed` |
| code | `:syntax-keyword :syntax-string :syntax-number :syntax-attr :syntax-comment` (highlighted code blocks in md docs: `:syntax-keyword` also colors tags and removed diff lines, `:syntax-string` added diff lines, `:syntax-number` literals, `:syntax-comment` diff headers and doctypes) |
| `:state` marks | `:state-new :state-in-progress :state-blocked :state-done` |
| type colors | `:node-saturation :node-lightness :box-saturation :box-lightness :neutral-node-lightness :neutral-box-lightness` (0–100), `:box-fill-alpha` (0–1) |

(`:on-accent`: text on accent-colored buttons and hints)

Colors are strings: `#rgb`, `#rgba`, `#rrggbb`, `#rrggbbaa`, or
`rgb()`/`rgba()`/`hsl()`/`hsla()`. Named colors aren't accepted. Each `:type` keeps its hue in every theme: the type-color keys
set only saturation and lightness, and the `neutral` ones the grey of
untyped nodes and boxes. An unknown theme, key or value is skipped with a
warning and the rest of the theme applies. Custom colors get no contrast
check.

## Comparing two versions

A comparison is a graph against a *fork* of itself, named by a suffix:

    simpleviz fork graph.edn next      # graph-next.edn, plus a fork of every file graph.edn refs
    simpleviz graph.edn next           # compare graph.edn (old) → graph-next.edn (new)
    simpleviz promote graph.edn next   # each fork replaces its original

`fork` copies the file, and every file reachable through `:ref`, to
`<name>-<suffix>.<ext>` siblings. Refs inside the copies stay as they are.
`promote` walks the fork's refs and moves every fork it finds over its
original. Forks outside that closure are left alone.

Both files render as one merged diagram. Added elements get a green `+` ring
and modified ones an amber `~` ring (select one for an old → new attribute
list). Removed ones stay visible as red, dashed ghosts. Nodes and boxes match
by key, edges by endpoints; flipping the pair or changing `:direction` counts
as modified. The layout follows the new file, and removed elements keep their
old place. A collapsed box that hides a change shows an amber dot. The legend
at the top counts the changes per status (click a row to step through them)
and has the old|new toggle that picks which file edits go to. Both files
live-reload.

Following a ref opens the referenced file's own comparison. A referenced
file without a fork shows as unchanged, and the first edit to its new side
creates the fork. A fork without an original shows everything as added, and
the first edit to its old side creates the original. The file the server
starts with needs its fork.

Try it: `simpleviz demo` serves this comparison of the bundled examples;
select the API node and press `f r`. Add `--no-open` to print the URL
without opening a browser.

## Editing

The page can edit map-form EDN files. An edit patches the file in place,
keeps comments and formatting outside the changed value, and reaches the page
through the usual live reload. Exported PNGs and SVGs, and pre-v2 vector-form files, are
read-only.

**Inspector.** Click a value or its ✎ to edit it. Scalars edit as text and
collections as EDN. Enter commits, Shift+Enter inserts a line break, Escape
cancels. `×` deletes an attribute and the bottom row adds one. The `id` row
renames a node or box, and its edges and box memberships follow. Setting
`name` also renames, to the id derived from it: lowercased, every run of
characters that can't appear in a keyword (anything but letters, digits and
`*+!_'?<>=./-`) turned into one `-`, with no `-` at either end. So
"Web Server (v2)" becomes `web-server-v2`. If that id is taken, the whole
edit is rejected. A name with no usable characters leaves the id alone.
Edges have no id; change their endpoints from the toolbar.

**Toolbar.** The toolbar at the bottom shows the tools for the current
selection, or with nothing selected `new` (node, box), `select` and `paste`. Creation prompts derive
the id from the name as above and accept `name::type`, so
`Web Server::frontend` creates `web-server` with type "frontend". Pick modes
wait for a click on the canvas. Every tool has a chord, shown on its button.
Chords work while no text field has focus; typing the first key opens a
pop-out above the toolbar listing what comes next, and its entries can be
clicked too. Esc cancels a pending chord or pick. The toolbar shows one
button per first key — `new`, `add`, `rename / remove`, `follow` — whose
options pop out the same way.

| Chord | Selection | Action |
| --- | --- | --- |
| `d d` | any | delete; a node or box also loses its edges and its box membership |
| `e 1` `e 2` `e 3` `e 4` | edge | direction → ← ↔ — |
| `c s` / `c t` | edge | change source / target (click the new endpoint) |
| `c b` | node | turn it into a box of the same id, empty; its attributes, edges and box stay |
| `c n` | box | turn it into a node of the same id; what it held moves beside it, into the box it was in, each connected to it by a new edge (unless one is there) |
| `a e` | node, box | add edge (click the other endpoint, then name it or leave it empty) |
| `a b` | node / box | add to a box / add a box as member (click it); it leaves the box it was in |
| `a s` | node | open its sketch, a new one when it has none (see [Sketches](#sketches)) |
| `a n` | box | add a node as member (click it); it leaves the box it was in |
| `r n` | box | remove node (click a member; it moves to the enclosing box or out) |
| `r b` | node | remove from box (it moves to the enclosing box or out) |
| `n n n` | none / node / box | new node / new node connected to the selection / new node inside the box |
| `n n b` | none / box | new empty box / new empty box inside the box |
| `n n s` | node, box | new node next to the selection (same box), unconnected |
| `n n c` | node, box | new node connected from the selection, in the same box |
| `n n i` | node, box | new node connected to the selection (new → selected), in the same box |
| `n n e` | edge | split the edge: A→B becomes A→X→B; A→X keeps the edge's attributes, X→B gets its direction |
| `n b` | node, box | wrap the selection in a new box, in the selection's place |
| `r r` | node, box | rename the id |
| `f r` | node, edge, box | follow the `:ref` |
| `f p` | node, box | follow the pair; with several, `f p 1`…`f p 9` (numbered in the inspector) |
| `f m` | node, box | open the `:md-ref` doc in the text panel |
| `s s` | any | select mode: click nodes and boxes to add them to the selection or drop them |
| `s a` | any | select mode with every node and box selected |
| `s r` | any | select mode: drag a rectangle; the nodes and boxes wholly inside join the selection |
| `y y` / `x x` / `d d` | select mode | copy / cut / delete the selection — a box with what it holds, and the edges among them all |
| `p p` | none / node / box | paste what was copied or cut, here or in another graph — into the selected box, else at the top level |
| `?` | any | toggle the help panel |

**Copy and paste.** `y y` and `x x` put the selection on the clipboard as
the EDN of a graph of its own — nodes, edges and boxes as the file writes
them — so `p p` pastes it into any graph, in any simpleviz tab, and a text
editor takes it too. Pasting a node or box whose id the graph already uses
(or an edge or box names) gives it the first free `-1`, `-2`, …, on its id
and its `:name`; the edges and box members among the pasted elements follow
the new ids. A pasted element loses its `:pos`, so manual layout puts it
under the rest. The browser may ask once before `p p` reads the clipboard.
Esc ends select mode.

**Layout and undo.** A relayout after an edit starts from the previous
positions, so existing elements stay put and a new node appears next to the
one it connects to. ▦ (top right) runs a fresh layout; it's disabled while the
layout is already fresh. Ctrl+Z or ↶ undoes the last edit, from an undo stack
per file that all viewers share (100 entries).

**Security.** The server binds to loopback only and accepts writes only from
its own `localhost`/`127.0.0.1` origin. It answers only requests addressed
to `localhost`, `127.0.0.1` or `[::1]`, so a web page that points its own
name at 127.0.0.1 (DNS rebinding) can't read the served files. Loopback is
open to every user of the machine (and to containers on its network), so
each server also makes a random token at start and answers only below it:
the URL it prints, `http://localhost:<port>/<token>`, is the key to the
served files, so share it as you would them. It changes on every start.
The browser gets it through a file only you can read, not through the
opener's command line, which `ps` shows to everyone, and no page sends it
on as a referrer. `simpleviz servers` lists your running servers, the URL
and the file each serves, a line each.

## Manual layout

Graphs lay themselves out left to right (ELK's layered layout). To place
things yourself, press **✥** (top right):

- The first time, every top-level node and box gets a `:pos [col row]` —
  the grid cell nearest where the layout had it — in one edit (Ctrl+Z
  takes it back). From then on the file is laid out by hand.
- While ✥ is on, the canvas shows the grid's dots and dragging a node or
  box moves it, cell by cell, inside what holds it; letting go writes its
  new `:pos`. A press picks the innermost thing under the pointer, a node
  before a box: drag a box by its header or an empty part of it — what is
  inside moves along. ✥ again, or Esc, and dragging pans again.
- Inside a box, `:pos` counts cells from the box's inside, so a box keeps
  its contents' cells wherever it goes. Until you drag something inside a
  box, the box lays its inside out automatically. The first drag inside
  gives everything in it the cell nearest where it was, in the same edit,
  and from then on the box fits what it holds: it grows or shrinks as you
  drag. Nested boxes work the same way, a box in a box being placed in
  its parent's cells.
- Edges between elements placed by hand, and into the nodes inside their
  boxes, run level or plumb, however big the boxes are: level when their
  ends share rows — through the middle of the rows they share, several
  edges between the same two spread across them — plumb when they share
  columns. Ends that share neither get one right-angled bend, leaving
  along the longer way first. When that line would run through an
  element, the next of these that doesn't is taken — a level edge may so
  bend round a node in its way — and only when all are blocked does an
  edge cross an element. Edges can run along one another. The label sits
  in the middle of the longest leg. Edges inside a box laid out
  automatically are routed as before.
- A new element without `:pos` waits in a row under the rest of what
  holds it until you drag it somewhere. Moving an element into or out of
  a box drops its `:pos` (it counted from the box it was in); wrapping
  one in a new box gives the box its cell.
- While ✥ is on, a small ring marks each end of an edge routed this way.
  Drag one along the sides of its node or box — it snaps to half cells
  and keeps off the corners — and letting go writes the edge's `:ends`:
  `{[:a :c] {:ends [[:bottom 20] nil]}}` puts the end at `:a` on its
  bottom side, 20 px from its left, and leaves the end at `:c` free.
  `:ends` holds one entry per end of the edge's key, in its order,
  whatever its `:direction`: `nil` or `[side offset]`, side `:top`,
  `:right`, `:bottom` or `:left`, offset in px from the side's top or
  left end. An edge keeps to an end put there even when that means a
  detour, or running through an element; a free end takes the side and
  spot that keep the edge straightest. Pull apart edges that run along
  one another this way. Where ends coincide, a press takes the selected
  edge, else the one drawn last. Changing an edge's source or target
  (`c s`, `c t`, `n n e`) frees the end that moved; an offset past the
  end of a side that has since shrunk sits near its end.
- **auto** (shown while arranging) drops every `:pos` and `:ends`, after
  asking: the graph is laid out automatically again.
- Cells count from 0, up to 10000. A `:pos` that isn't two whole numbers,
  or one inside a box that has no `:pos` of its own, warns and is
  ignored. Moving an element is an edit like any other, so a comparison
  marks it modified. Arranging needs an editable file and isn't offered
  while comparing.

## Steps

`:steps` turns one graph into a sequence of states — how a system grows,
a migration, a request moving through it. Each step is an
[editscript](https://github.com/juji-io/editscript) edit vector applied
to the state before it; the file as written is the start:

    {:nodes {:api {:name "API"} :db {:type "database"}}
     :edges {[:api :db] {:direction :->}}
     :steps [{:name "add a cache"
              :edits [[[:nodes :cache] :+ {:type "cache"}]
                      [[:edges [:api :cache]] :+ {:direction :<->}]]}
             {:name "rename the API"
              :edits [[[:nodes :api :name] :r "Gateway"]]}]}

An edit is `[path op value]`: the path walks the graph like `get-in`
(an edge by its key, a box member by its id), op is `:+` add, `:-`
remove (no value) or `:r` replace. `simpleviz demo` brings `steps.edn`.

- **Steps** (bottom left of the page) lists them: click one, or ◂ ▸, to
  show that state. The page animates the change — what stays moves to
  its new place, what goes fades out, what comes fades in — and a step
  shown the first time is laid out from the one shown, so what stays
  stays put.
- **+** adds an empty step after the one shown, and shows it. While a
  step shows, every edit in the page — the inspector, the toolbar, the
  chords, paste, ✥ — changes that step: the page stores the diff from
  the state before as its `:edits`. The steps after it keep their edits
  and build on the changed state. The start is the file as written, as
  before. The theme always belongs to the file.
- Below the list, the step shown has its name (Enter saves it),
  **edits** — its edit vector as text, saved with Save or Ctrl+Enter,
  refused when it does not apply — and **delete**.
- **compare with** (under the list) compares the step shown with
  another: the graph shows what changes from that step (old, its entry
  dashed) to the one shown (new), styled like
  [a comparison with a fork](#comparing-two-versions) — rings, the
  legend with its counts, the old → new list in the inspector. Clicking
  a step compares it instead; × stops. Either can come first, so
  comparing a later step with an earlier one shows what it takes back.
  A comparison is read-only. `/api/graph?steps=0,3` answers the same
  union graph.
- Presenting a deck, a graph with steps shows **◂ · Next ▸** at the
  bottom right: each step animates in and the view fits the graph. The
  arrow keys still step through the slides. The deck's PDF has a page
  per step.
- A slide's link picks the step: `> [the cache](flow.edn?step=2)` shows
  step 2, `?step=start` the file as written, `?step=add%20a%20cache` the
  first step of that name (a number is always the step's number), and
  `?step=1..3` compares step 1 with step 3 — Next then goes on comparing
  with step 1. The next slide on the same graph animates to its own
  step; after one with `?step=`, a slide on it without shows the start.
  A step the graph doesn't have shows the start and the banner says
  why; `?step=` and `?compare=` don't go together. In the PDF such a
  slide has the one page of the step it names.
- A step that does not apply — its path names something that isn't
  there, its `:edits` is no edit vector — warns and leaves the state as
  it was, and `simpleviz check` reports it. Editing a step rewrites only
  that step's `:edits`, so comments elsewhere in the file survive; a
  comment inside its `:edits` doesn't.
- Steps are ignored while comparing a file with its fork.

## Editing docs

"Open md" (`f m`) opens the `.md` file an element's `:md-ref` names in a
plain-text panel on the right, wider than the inspector — spellchecked,
its markdown colored; ⤢ makes it fill the window and Esc docks it again.
The panel stays open while you select other elements or follow refs.

- Ctrl+S (Cmd+S) or Save writes the file, and so do closing the panel and
  opening another doc. ● marks unsaved changes; closing the browser tab
  with unsaved changes asks first.
- A file that doesn't exist yet opens empty, marked "new file", and is
  created, with its folders, on the first save.
- The panel follows the file on disk: without unsaved changes it shows
  what someone else wrote; with unsaved changes it says "changed on disk"
  — Reload takes the file, Overwrite keeps your text. A save is refused
  while an agent holds the file's lock.
- Format tidies the markdown — in the panel, and on an md page while
  you edit: one space after a heading's `#`s and no closing ones, a
  blank line around unindented headings, table columns aligned, `-`
  for bullets (when that would join two lists, every bullet stays), no
  trailing spaces but a line break's two, one blank line between
  blocks. Code stays as it is, and so does how simpleviz renders the
  text: a change that would alter it is left out. Ctrl+Z (Cmd+Z)
  undoes it, `u` in vi mode.
- Same path rules as refs: relative to the graph file, never above the
  served folder. Only `.md` files in UTF-8, up to 1 MiB.

### vi mode

The **vi** button above a doc's text (the `:md-ref` panel, or an md page
in Edit) turns on vi keys. It stays on for every doc and every port
until you turn it off. A status line under the text shows the mode, the
keys typed so far and the `:` or `/` command being typed.

- Modes: Esc for normal, `i a I A o O` for insert, `v` and `V` to select
  characters or lines. Insert mode types like the plain text field.
- Moves, with a count: `h j k l`, `w b e W B E`, `0 ^ $`, `gg G` (`5G`
  goes to line 5), `f t F T` with `;` `,`, `{ }` between paragraphs,
  `/` `?` with `n N`, which search the plain text and wrap.
- Operators `d c y` take a move or a text object — `iw aw iW aW`,
  quotes `i" a"` (likewise `'` and backticks), brackets `i( a( ib i[ a[ i{ a{ iB i< a<` —
  and `dd cc yy` act on lines. `x X s S D C Y r J ~ p P` as in vim;
  one unnamed register, not the clipboard.
- `u` and Ctrl+R undo and redo, `.` repeats the last change.
- `:w` saves, `:q` closes the panel (an md page shows its text read
  instead) — saving, as closing does — `:wq` or `:x` does both, and
  `:q!` drops the unsaved edits, then closes. `:12` goes to line 12.
  Ctrl+S saves in any mode.
- A bare Esc in normal mode still docks a full-window panel; Ctrl, Cmd
  and Alt keys stay the browser's. Paste in insert mode — outside it a
  paste does nothing. Not there: macros, marks, named
  registers, `:s`, Ctrl+V block selection.

## md pages

`simpleviz notes.md` serves a markdown file: the page shows it
rendered, in a centered column about 90 characters wide. Edit (top
right of the column) switches to the plain text, Read back. Link graphs
and other docs with plain markdown links, which GitHub and every editor
understand too:

    The flow is in [the payment graph](pay/flow.edn).
    See [auth](auth.md) and the [token states][tokens].

    [tokens]: diagrams/tokens.edn

- The rendering covers what GitHub shows: headings (`#`, or a line of
  `=` under the text), paragraphs and line breaks (two spaces or a `\`
  at the end of a line), **bold**, *italic*, ~~strikethrough~~,
  blockquotes, horizontal rules, lists and task lists (`- [x]`), links,
  images, tables, footnotes (`[^1]` and `[^1]: …`), fenced and indented
  code blocks and `code spans`; anything else — raw HTML, emoji
  shortcodes, `==highlight==` — shows as written. Web links open in a
  new tab.
- A fenced code block is highlighted, in the theme's colors, when the
  first word after its opening fence names one of these languages (any
  case): `clojure` `clj` `cljs` `cljc` `edn`, `bash` `sh` `shell` `zsh`
  `console`, `python` `py`, `yaml` `yml`, `toml`, `dockerfile` `docker`,
  `javascript` `js` `jsx` `mjs`, `typescript` `ts` `tsx`, `java`, `go`
  `golang`, `rust` `rs`, `c` `h` `cpp` `c++`, `csharp` `cs` `c#`, `kotlin`
  `kt`, `json` `jsonc`, `sql`, `diff` `patch`, `html` `xml` `svg` and
  `css`. Any other language, or none, shows plain. The plain text editor
  stays plain.
- An image shows as the picture: a `.png`, `.svg`, `.jpg`, `.jpeg`,
  `.gif` or `.webp` of the served folder, or a web URL. An exported
  graph is also its link: a click opens it beside the text.
- A video (`.mp4` or `.webm`) written as an image, `![x](clip.mp4)`, plays
  in the text; a plain link to one plays it over the page.
- A line of just `---` is a horizontal rule, never the underline of a
  heading — in a presentation it starts the next slide.
- In the plain text, each line with a followable link gets a » in the
  gutter beside it; a line with several shows »2, »3 … and lists them.
- Following a graph, or an exported PNG or SVG — a click on its link or
  its » — moves the column to the left and opens it to the right of the
  text; the link and its » light up. It works like any graph:
  inspect, edit, export. "⤢ full view" opens it on its own (its crumb
  leads back to the md page, the graph beside it again), × closes it.
  The URL keeps it, so a reload shows it again. A ref followed from it,
  or its `:md-ref`, opens in place of the md page. A graph with its own
  `:theme` colors the whole page while it's open.
- A link to an `.edn` file in the md file's folder or below that isn't
  there yet opens a choice on the right instead: "Create an empty
  graph", or start it as a copy of any graph of the served folder (a
  filter narrows the list). The copy is byte for byte, so its `:ref`
  paths stay as written. A missing graph above the md file's folder is
  created empty, as a followed ref is.
- Following an md file opens it in place of this one, and the trail at
  the top leads back.
- `?compare=<suffix>` on a link to a graph shows it compared with its
  fork, as `simpleviz graph.edn <suffix>` does — added, modified and
  removed marked, both sides live and editable — while the file's other
  links keep opening plain graphs:

      The API before and after: [api change](api.edn?compare=next)

  Refs and pairs followed from it, and ⤢ full view, stay in that
  comparison; an md file reached from it is not compared. The URL
  (`compare=next`) and the trail keep it, so crumbs, back and a reload
  restore it. A missing fork shows the graph unchanged — `simpleviz
  check` warns about it. On GitHub the link still opens `api.edn`. In a
  session started with a suffix every graph is compared already; a
  link's `?compare=` picks another fork.
- `#<id>` on a link to a graph selects that node or box and centers it,
  opening the boxes around it; `#<id>,<id>` does so for the edge between
  the two, in either order. With `?compare=` it comes last:

      [The API](api.edn#api) answers [the web app's call](api.edn#web,api).

  An id is written as in the file, without its colon, a space as `%20`; a
  node goes before a box of the same id. When the graph shows already,
  only the selection moves. The link before a slide (`>`, `>>`) ignores
  it. An id the graph doesn't have shows a message, and `simpleviz check`
  warns about it.
- Followable: inline links, images, reference links and their
  definitions, to `.edn`, `.png`, `.svg` and `.md` files. Relative to
  the md file, never above the served folder; `#section` on an md
  file and `?query` are ignored, except `?compare=`. Links in code blocks and code spans, web links and other
  file types get no », and links to other file types don't follow.
- Unsaved text is saved before the page changes — with a link, a crumb,
  or the browser's back and forward; if the save fails, the page stays.
- A `:ref` on a graph element may name an `.md` file: following it
  opens the md page. `:md-ref` still opens the doc beside the graph,
  and its links work the same way.
- md files can't be compared or forked, and export only as the PDF of
  their slides (see [Presenting](#presenting)); `simpleviz notes.md
  next` is refused.

### Table formulas

A table cell starting with `=(` is a formula. The page shows its
result, and the formula when you hover the cell. A
```` ```simpleviz-table ```` block right above the table formats its
cells:

    ```simpleviz-table
    [:c] #(str %1 " €")
    [:d] #(str (* %1 100) "%")
    [:d 3] (fn [v ctx] {:color "green"})
    ```

    | item | qty | price | share |
    |------|----:|------:|------:|
    | tea  | 2   | 3.5   | 0.1   |
    | milk | 1   | 1.2   | 0.25  |
    | sum  | =(sum :b) | =(sum :c) | =(sum :d 1 2) |

- Columns are letters (`:a`, `:b`, … `:z`, `:aa`). Rows are the body
  rows, counted from 1. A range is a column, then no row (the whole
  column), one row, or a first and a last row; ranges follow each other
  flat: `(sum :a 4 8 :b 1 4)` adds rows 4 to 8 of column a and rows 1
  to 4 of column b. A row past the table is an error, never cut off.
- A cell's value is its number, written plainly (`12`, `-3`, `1.5`),
  else its text; a blank cell has none. `(table :a 1 3)` is the values
  of the range, as a vector; `sum`, `avg`, `count`, `min` and `max`
  take the same ranges and count only the numbers. Without a column
  keyword `count`, `min` and `max` are Clojure's own, and `sum` and
  `avg` take numbers or a collection. Everything else is plain Clojure:
  `(reduce * (table :b))`, `(format "%.2f" (avg :c))`. Formula cells
  are in no range, so a totals row can sum its whole column.
- The block holds pairs of a range and a fn. Each cell's value — a
  formula's result, else the cell's own — goes through the fn of every
  pair covering it, top to bottom, as its first argument; the second is
  the cell's place, `{:row 2 :col :b :raw "…"}`, and a fn may take only
  the first. A string or number it returns is what the cell shows (and
  what the next fn gets): `#(str %1 " €")`, or
  `#(clojure.string/replace (str %1) "." ",")` for a decimal comma. A
  map colours the cell — `:color`, `:background`, `:border`, each a
  colour name, `#hex`, `rgb()` or `hsl()` — and its `:text`, if any,
  replaces the value: `(fn [v _] (if (neg? v) {:color "red"} v))`.
  Formulas always see the unformatted values. Blank cells are left
  alone. The page hides the block; a block with no table right below
  it is ordinary code.
- A block may start with data: `>> [sales](data/sales.csv)`, a link
  to a `.csv`, `.jsonl`, `.json` or `.edn` file (relative to the md
  file, inside the served folder, at most 50 MiB), then optionally
  `>> [:item :qty [:price :net]]`, its fields. Then the table's
  formulas work on that data, not on the table: columns are letters in
  the order of the fields, rows the records from 1, so `(sum :b)` adds
  every qty. `(rows)` is every record as a map, `{:a "tea" :b 2 :c 3.5}`,
  for anything else — `(count (filter #(= "tea" (:a %)) (rows)))`. No
  row of the data shows on its own: each cell you want is a formula.
  The block's other pairs still format the table's cells.

      ```simpleviz-table
      >> [sales](data/sales.jsonl)
      >> [:item :qty [:price :net]]
      [:b] #(str %1 " €")
      ```

      | what       | value |
      |------------|------:|
      | items sold | =(sum :b) |
      | revenue    | =(reduce + (map #(* (or (:b %) 0) (or (:c %) 0)) (rows))) |

  A csv's first line names its columns; without fields every column
  counts, in order, and fields pick them by name: `>> ["item" "qty"]`.
  A json file is an array of objects, a jsonl file one object per line,
  an edn file a vector of maps; they need the fields — a keyword or
  string is a key, a vector a path into nested objects and arrays. A
  value that isn't there is nil, which `sum` and the others skip and
  plain Clojure has to allow for. Numbers and text stay as they are in
  json and edn, anything else becomes its printed form; in a csv a
  plain number is a number. The data is read whenever the page
  calculates the table.
- A formula or fn that fails shows its error in the cell; when the
  block or its data fails, every formula of its table shows why.
- The formulas run in a sandbox ([SCI](https://github.com/babashka/sci)):
  no files, no network, no Java interop — in a bb process of their own
  that the server starts for each page and that is gone after it, so
  nothing a formula does outlives it. A formula has a second; the
  process is killed when its formulas run past their time or their
  results pass 4 MiB, and has 2 GiB of memory.

### Charts

A ```` ```simpleviz-chart-table ```` block right below a table (blank
lines between allowed, one per table) shows the table as a chart; a
```` ```simpleviz-chart ```` block charts a data file alone. The block
holds one EDN map, after the data lines of a chart alone:

    ```simpleviz-chart-table
    {:kind :bar :x :a :y [:b :c] :rows [1 4] :stack true :title "Sales"}
    ```

- `:kind` is `:bar`, `:line` or `:scatter`. `:x` is one column, `:y` one
  or a vector of them, as column letters. `:rows [from to]` picks body
  rows, counted from 1. `:stack true` stacks the bars and `:horizontal
  true` lays them on their side; both only change bars. `:title` is a
  string. Any other key is an error.
- Of a table: a cell's number is its plain number, or a formula's result
  when that is a number. The formatting of a `simpleviz-table` block
  never reaches the chart. A category label is the cell as shown,
  formatted. The page shows the chart instead of the table, with a
  Table button to switch; the choice holds while the page re-renders.
  When the chart fails, the table shows, with the error above it.
- Alone: `>> [text](data.csv)`, then `>> [fields]`, then the map, the
  same data lines as a `simpleviz-table` block (formats, paths, the 50
  MiB limit). The fields are required, and the letters follow their
  order. Each record is a row. A chart draws at most 20000 rows; past
  that, or with none, it shows an error.
- Series take eight fixed colours, in order. A legend names the series
  when there are two or more. A line or scatter has a numeric x axis
  when every x it has is a number; a record without an x is left out.
  Bars always start at 0; lines and dots fit their axis to the values.
- A `simpleviz-chart-table` block with no table right above it, or a
  chart block never closed, is ordinary code. `simpleviz check` warns about it, about a map that
  doesn't read or names a column or row that isn't there, and about
  data that can't be read.

### Presenting

Present (top right of the column) shows the md page as slides, one at a
time. A line of just `---` starts the next slide; a slide whose first
line is `>` and a link shows the linked file to the right of its text:

    ---
    # Payments
    ## how a charge flows
    the platform team

    ---
    > [the flow](pay/flow.edn)
    # The flow

    - the API validates, the worker charges
    ---
    > [notes](./notes.md)
    # Open questions

- The first slide is the title slide, centered — unless it has a `>` link.
  Empty slides are dropped, so a deck may start and end with `---`;
  `---` inside a fenced code block is code.
- `>` takes a graph (`.edn`, or an exported `.png` or `.svg`), an md
  file (shown rendered) or a picture (`.png`, `.svg`, `.jpg`, `.jpeg`,
  `.gif`, `.webp` without simpleviz EDN in it) or a video (`.mp4`,
  `.webm`) — `> [text](path)`, or `> ![alt](pic.png)` for a picture. A
  video starts when you press play; space works once you clicked it. The
  PDF shows its first frame. Being a link, it gets its » in Edit
  and `simpleviz check` reports it when broken. Only a line that is just
  that one link counts, and only when the next line doesn't go on with
  `>`; any other `>` line is a quote, as in markdown.
  `>>` works the same, and takes a plain `>> path` too.
  `> [the change](pay/flow.edn?compare=next)` shows the graph
  compared with its fork. The path is relative to the md file, never above the served
  folder.
- → ↓ space and Page Down step forward, ← ↑ and Page Up back, Home and
  End jump to the first and last slide. Esc closes the inspector, else
  leaves; so does "Leave presentation", the only control shown.
- A graph beside a slide works as usual — hover, click to inspect
  (read-only), pan, zoom, collapse and expand boxes — but nothing in it
  can be edited, and refs and pairs don't follow. Links on a slide are
  text, except web links.
- The URL keeps the slide (`?slide=3`), so a reload shows it again. The
  text follows the file on disk while you present.
- `simpleviz export talk.md talk.pdf [--theme <name>] [--force]` writes
  the deck as a PDF, one 1280×720 page per slide, in a headless Chrome
  or Chromium (see [From the terminal](#from-the-terminal)). Each page
  shows what presenting shows: the slide, what its `>` names beside it
  (a graph as drawn when presented, boxes collapsed or not, in vector),
  and its number. A slide whose graph has `:steps` gets a page per
  step, the slide's text on each, the graph in that state and the
  step's number and name at the bottom right, as presenting shows them
  (`wrote talk.pdf (8 slides, 13 pages)`); a
  question shows its choices, unanswered, without Submit. Text that
  overflows a slide is cut off, as it would scroll when presenting. A
  `>` that can't show prints why on its page and on stderr
  (`simpleviz: slide 3: …`); a deck without slides is refused.
- `simpleviz init talk.md -t presentation` writes a deck to start from,
  and `talk.edn` beside it for its graph slide. `simpleviz demo` brings
  `deck.md`, a deck about decks, and `quiz.md`, a quiz on the demo graph
  with every kind of question.

### Questions

A slide whose first line is `?? name` asks a question: its task list
gives the choices, shown as boxes under the text, and `[x]` marks the
right one. Lines indented under a choice explain it.

    ---
    ??? storage
    # Where should session state live?

    - [ ] In each node's memory
      > Gone on restart, and the other nodes never see it.
    - [x] In Redis, shared by all nodes
      > Right: every node reads the same session.
    ---
    ?? confidence
    # How confident are you in the design?

    - [ ] Very
    - [ ] Not at all

- `??` takes a click at any time, and a new click changes the answer.
- `???` asks for Submit, and → stops there until then. Submitted, the
  answer is locked: the right choice is marked, and the explanation of
  the one picked shows.
- A question without an `[x]` is a poll: answered, with no right
  choice to mark.
- A question takes 2 to 4 choices; with fewer or more the slide says so
  and shows its list as text, and `simpleviz check` reports it. `>` and `??` go together in the first
  lines, in either order, blank lines between them allowed. The choices
  show under all of the slide's text, so text written after the list
  shows above them.
- The answers go to `talk.answers.edn` beside `talk.md`, as you give
  them — `{"storage" {:answer "In Redis, shared by all nodes" :num 1}}`,
  `:num` counting the choices from 0 — so an agent presenting the deck
  can read them and write the next slide. Presenting again starts from
  that file: delete it to ask again. An answer the server can't write
  stays in the page — the deck goes on — and every slide says which
  answers are not in the file. The server writes the file whole, so
  comments in it don't survive an answer, and a file it can't read is
  never overwritten.

## Following refs

A `:ref` on a node, box or edge names another graph file by a path relative
to the file it's in. With the element selected, "follow ref" (`f r`) opens
that graph in place. The trail at the top leads back, and so does the
browser's back button.

- Refs may use `..` but can't leave the folder of the file the server
  started with. They must point at an `.edn` file, an exported `.png` or
  `.svg`, an `.md` file (which opens as an md page), or a video (see
  [Pictures and videos](#pictures-and-videos)).
- Following a ref to a missing `.edn` file creates it as an empty graph,
  folders included. In a comparison, only the side picked by the old|new
  toggle is created.
- A ref names the original, never a fork: `x-next.edn` is refused while
  comparing with `next`.
- A graph served from a PNG or SVG can't follow refs.

In `examples/demo.edn` the API node refs `api/internals.edn`, whose
"Demo overview" node refs back.

## Pictures and videos

    {:nodes {:shop {:name "Web shop" :image "img/shop.png"}
             :tour {:name "Walkthrough" :ref "clips/tour.mp4"}}}

- `:image` on a node shows that picture above its name: a `.png`, `.svg`,
  `.jpg`, `.jpeg`, `.gif` (its first frame) or `.webp` file, by a path
  relative to the graph's file, never above the served folder. It keeps
  its own size up to 220 × 160 px and is scaled down to fit beyond that.
- A picture written again shows at once. Exported PNGs and SVGs contain
  the pictures, at full size, so large photos make large files. Opened
  again as a graph, an export reads them from the folder it is in; an
  exported comparison shows none.
- Any other `:image` value, such as a container image (`"nginx:1.27"`), is
  an ordinary attribute. A picture file that isn't there, a web address,
  or a picture on a box or edge is a warning.
- A `:ref` to an `.mp4` or `.webm` file marks the node with ▶, and "follow
  ref" (`f r`) plays the video over the page. Esc, × or a click beside it
  closes it. What plays depends on your browser: H.264 in `.mp4` works in
  nearly all of them, though some Chromium builds leave it out.
- A video isn't forked, and one that isn't there is a warning. It plays
  where refs can be followed, so not from a graph beside a slide.
- An md page plays videos too: `![a tour](clips/tour.mp4)` in the text,
  `[a tour](clips/tour.mp4)` over the page, and a slide's
  `> [a tour](clips/tour.mp4)` beside it.

## Sketches

A node can hold a drawing. Select it and press `a s` (add ▸ sketch), or
double-click the sketch of a node that has one: it opens large over the
page, and the node shows it above its name.

- Tools: select (`v`), area (`s`), rectangle (`r`), ellipse (`o`), line (`l`), arrow
  (`a`), text (`t`), pen (`p`) and picture (`i`), a picture file of the
  served folder.
- To select several objects, drag an area around them: with select from an
  empty spot, with area from anywhere, also on top of an object. It takes
  what is wholly inside; with Shift it adds to the selection, and Shift+click
  adds or removes one object. Moving, arrow keys, color, fill, `d`, `]`, `[`
  and Delete then act on all of them, and the corners of the frame around
  them resize them together: Shift keeps the proportions, as a picture
  among them always does.
- With select, drag an object to move it and its handles to resize it;
  Shift keeps its proportions. Arrow keys nudge it, by 10 with Shift. `d`
  duplicates, `]` and `[` bring it to the front and the back, Delete
  removes. Double-click a shape or a label to type into it.
- Scroll over the sketch to zoom in and out around the pointer, or press
  `+` and `-`; `0`, or the percentage at the top, shows all of it again.
  Hold Space and drag, or drag with the middle mouse button, to move around.
  Zooming changes nothing in the file.
- Every change is saved to the graph file, which rewrites the `:sketch`:
  comments inside it are lost. Ctrl+Z in the sketch undoes
  what you changed since you opened it. Esc closes it.
- **Ratio** is the sketch's width to its height: 1:1, 4:3, 16:9, 3:4 or
  9:16, in the file `:sketch-ratio [16 9]`. Objects keep their place when it
  changes; what no longer fits the page is cut off, and shows dimmed in the
  editor.
- **In the node** is how large the node shows it: small, medium, large or
  huge, in the file `:sketch-scale :large`. The drawing is a vector graphic
  and grows with it.
- For an exact size in pixels, an icon's say, write `:sketch-size [32 32]`
  in the file, 8 to 1920 a side; it counts instead of the two. Choosing a
  ratio or a size in the editor replaces it.
- **Sync to** names a `.png` or `.svg`, relative to the graph's file, that
  the sketch is written to whenever it changes, without a background. An
  `.svg` is a vector graphic, sharp at any size; a `.png` is 1920 pixels on
  its longer side, or as large as a `:sketch-size` says. It is the node's `:sync`. Your browser draws it, so the file
  follows while the graph is open in the page; `simpleviz export` doesn't
  write it. A picture that is there already and wasn't written this way is
  never overwritten, nor is the one of another graph: a fork served on its
  own warns until you name another file.

In the file:

    {:nodes {:login {:name "Login page"
                     :sketch-ratio [4 3]
                     :sketch-scale :medium
                     :sync "img/login.png"
                     :sketch [{:shape :rect :at [20 20] :size [360 260] :text "Log in"}
                              {:shape :arrow :from [40 60] :to [120 60] :color "#1971c2"}
                              {:shape :text :at [30 240] :text "v2" :font-size 20}
                              {:shape :image :src "img/logo.svg" :at [300 40] :size [60 60]}
                              {:shape :pen :points [[40 200] [60 190] [80 205]]}]}}}

The longer side of the page is 400 units, whatever its size, and
later objects cover earlier ones. `:rect`, `:ellipse`, `:line` and
`:arrow` (`:from`, `:to`), `:text`, `:pen` and `:image` are the shapes;
all but `:image` take a `:color`, and `:fill true` tints a rectangle or
ellipse. An object that can't be drawn is a warning.

At a step, the sketch is that step's; `:sync` writes the one of the file as
written. In a comparison, and in a graph served from a PNG or SVG, a
sketch can be looked at but not changed, and nothing syncs. `tar` packs
the pictures in it.

## Pairs

A `:pair` on a node or box names the same thing in another graph file:
`"views/deploy.edn#api-svc"`, a path relative to the file the pair is in,
`#`, and a node or box id there. Several views take a vector of them.
The path follows the ref rules: `..` is fine, the served folder is the
limit, and a fork is refused.

- The ⇄ mark shows elements with pairs; a red ⇄ marks one with a broken
  pair. The inspector lists them: `→` for
  pairs declared here, `←` for pairs in other files that point here, so
  declaring one side is enough. Click one, or use "follow pair" (`f p`;
  with several, `f p 1`…`f p 9`, as the inspector numbers them),
  to open that graph with the element selected; the trail leads back.
- The server finds pairs pointing here by reading every `.edn` under the
  served root's folder, except dot-folders, `node_modules` and forks. A
  pair added in another file shows once this file reloads.
- A broken pair (missing file, missing id, a fork, a path out of the
  folder) is dimmed in the inspector and warns in the banner, in
  `simpleviz check` and in `/api/errors`. `check` treats the checked
  file's folder as the served folder and only checks pairs the file
  declares.
- Following a pair never creates a file. When the id is gone, the file
  still opens, with a banner naming what's missing.
- If both a node and a box have the id, the pair means the node.

## Exporting

⇩ (top right) opens the export menu. PNG downloads the whole graph as an
image, SVG as a vector drawing, which scales without blurring and keeps its
text as text. Both embed the source EDN (the SVG in its `<metadata>`); an
export made in compare mode embeds both files.

    simpleviz extract diagram.png            # print the embedded EDN (compare export: the new file)
    simpleviz extract diagram.png --old      # compare export: the old file
    simpleviz extract diagram.svg graph.edn  # write it to a file (never overwrites)

An exported PNG or SVG works anywhere an EDN file does, read-only:

    simpleviz diagram.png                    # serve the embedded graph
    simpleviz diagram.svg next               # compare against diagram-next.svg
    simpleviz compare-export.png             # reopen the full comparison

SVG fonts are referenced, not embedded. Browsers show the SVG exactly like the
page; other tools such as Inkscape may substitute a font, so label widths can
differ slightly from their boxes.

### From the terminal

`simpleviz export` writes the same file ⇩ downloads, without opening a window:
the page renders it in a headless Chrome or Chromium. For an md file it
writes the PDF of its slides.

    simpleviz export graph.edn graph.png               # PNG of graph.edn
    simpleviz export graph.edn next diff.svg           # compare export, both files embedded
    simpleviz export diagram.png diagram.svg           # re-export an export
    simpleviz export graph.edn graph.png --theme nord  # pick the theme
    simpleviz export talk.md talk.pdf                  # an md file's slides, a page each

- The format follows the output's extension, `.png` or `.svg` — or `.pdf`
  for an md file, the PDF of its slides (see [Presenting](#presenting)). An existing
  output is kept unless you pass `--force`.
- In a PNG or SVG every box is expanded, even in a big graph that the
  page opens collapsed. A PDF shows each graph as presenting does.
- The theme is the file's `:theme`. A file without one gets `--theme`, else
  light. The page's theme menu doesn't apply here. In a PDF, `--theme`
  paints the slides; a page whose graph has its own `:theme` takes it,
  as presenting does.
- simpleviz looks for `google-chrome`, `chromium`, `microsoft-edge` or
  `brave-browser` on your PATH, then for the macOS apps. Set
  `SIMPLEVIZ_BROWSER` to a path or command to pick one.
- A snap browser keeps its temporary profile in `~/snap/<name>/common/`,
  since a snap can't use the system's temp folder. simpleviz deletes it
  when it's done.

## Checking a file

The page shows a file's problems in banners. To get the same report
without a browser, for example from a script or an agent (`$URL` is the
URL the server printed, or one `simpleviz servers` lists):

    simpleviz check graph.edn                           # works without a server
    simpleviz check notes.md                            # an md file's broken links, questions and charts
    curl -s $URL/api/errors                             # the served file
    curl -s "$URL/api/errors?file=sub/api.edn"

`check` prints `error: ..` or one `warning: ..` line per warning and exits
1, or prints `ok`. The route answers `{"error":null,"warnings":[]}` for a
clean file. In compare mode `file` names the original, not the fork; the
report covers both sides, and each warning starts with its file's name.

For an md file, each warning names the line and the link: `line 3: pay.edn not found`, `line 7: ../x.edn leaves the served folder`. A link to an element is checked for it: `line 5: api.edn has no node, box or edge cache`. A link with `?compare=` is also checked for its fork: `line 4: api.edn: no api-next.edn — create it with: simpleviz fork api.edn next`, an invalid suffix, an md file, or a fork named instead of its original. A question slide without a name, or without 2 to 4 choices, is reported at its `??` line: `line 12: ?? storage takes 2 to 4 choices, - [ ] lines; it has 1`. A broken [chart](#charts) is reported at its fence: `line 20: chart: no column :c — the chart has 2`.

`/api/errors` takes `compare=<suffix>` as well, for the comparison a link opens: `/api/errors?file=api.edn&compare=next`.

## Packing a file to share

`simpleviz tar` packs a graph or md file, and every file it uses, into one
archive. Unpacked anywhere, the file opens as it does here:

    simpleviz tar talk.md                    # talk.tar.gz here, its files below talk/
    simpleviz tar graph.edn graph.tar        # an uncompressed tar
    simpleviz tar talk.md --force            # replace an existing archive

- A graph uses the files its `:ref`s, `:pair`s and `:image`s name, and an
  md file the files its links, pictures and videos name, its slides show
  beside them, and its table and chart blocks read their data from. The
  search follows each of those files in turn.
- A link with `?compare=<suffix>` also packs the fork of the graph and
  of each file it refs.
- Only files below the folder of the packed file go in. A link that
  leaves the folder, or names no file, is skipped with a warning.
  Web links are left out.
- The archive is `.tar.gz` (or `.tgz`) unless its name ends in `.tar`.
  An existing archive is kept unless you pass `--force`.
- A deck's answers file (`talk.answers.edn`) is not packed.

## Write locks

Agents and scripts that write a served file directly can coordinate through
an advisory lock per file:

    curl -X POST -H 'Content-Type: application/json' \
      -d '{"owner":"agent-a","path":"sub/api.edn"}' $URL/api/lock
    curl -X POST -H 'Content-Type: application/json' \
      -d '{"owner":"agent-a","path":"sub/api.edn"}' $URL/api/unlock

`path` is the file's name relative to the served folder (a fork is
`graph-next.edn`) and defaults to the root file. `/api/lock` answers
`{"ok":true,"ttl":60}`, or 409 `{"error":"locked by <owner>"}` while someone
else holds the lock. Locking again as the same owner renews the 60 seconds;
after that a forgotten lock expires. The page's edits to a locked file are
refused with the same message. Nothing stops a process that writes without
asking.

## Updating the agent plugins

`simpleviz update +ai` updates simpleviz, then the plugin of each agent
CLI on your PATH, `claude`, `codex`, `grok` and `agy` (Antigravity): it
installs the plugin (and adds the marketplace, which `agy` doesn't need)
where it's missing, and updates it where it's there. A tool that fails
doesn't stop the others; the command then exits 1. Restart Claude Code to
load the new plugin. The launcher of v0.35.0 and older ignores `+ai`: run
`simpleviz update` once, then `simpleviz update +ai`.

Claude Code updates marketplace plugins in the background. To update by hand,
say right after a release:

    /plugin marketplace update simpleviz
    claude plugin update simpleviz@simpleviz

Codex: refresh the marketplace, then add the plugin again (a clean
reinstall):

    codex plugin marketplace upgrade
    codex plugin add simpleviz@simpleviz

Grok: refresh the marketplace, then update the plugin:

    grok plugin marketplace update
    grok plugin update simpleviz

Antigravity: install the plugin from its folder on GitHub; installing again
replaces the copy that's there:

    agy plugin install https://github.com/sstoehrm/simpleviz/tree/main/plugins/simpleviz
