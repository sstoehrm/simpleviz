# Quizzes and polls

Slides that ask a question. SKILL.md covers slides themselves; read this
before writing a question or reading its answers.

## Quizzes

A slide whose first line is `?? name` (a name such as `cache-policy`)
asks a question; `simpleviz demo` brings `quiz.md` with every kind.

```markdown
---
> [the architecture](arch.edn)
??? storage
# Where should session state live?

- [ ] In each node's memory
  Gone on restart, and the other nodes never see it.
- [x] In Redis, shared by all nodes
  Right: every node reads the same session.
---
?? mood
# How clear was the walkthrough?

- [ ] Clear
- [ ] Some gaps
- [ ] Lost me
```

- The task list is the 2 to 4 choices: `- [x]` a right one, `- [ ]` the
  others; no `[x]` at all makes it a poll. Lines indented two or more
  spaces under a choice explain it. The slide's other text shows above
  the choices.
- `?? name` takes a click any time, and a new click changes the answer.
  `??? name` waits for Submit before the deck goes on, then locks the
  answer, marks the right choice and shows the explanation of the
  picked one only — put what everyone should read in the slide text.
- `>` and `??` may share a slide's first lines, in either order.
- Answers land in `talk.answers.edn` beside `talk.md` as
  `{"name" {:answer "choice text" :num 0-based-index}}`: one answer per
  question, the last one given — the presenter's click (say, the room's
  vote), not one per person. Read it to react, e.g. append the next
  slide. Presenting again starts from that file; delete it to ask again.
- Without a name or with the wrong number of choices the slide says so
  and shows the list as text; `simpleviz check` reports it: `line N: ??
  storage takes 2 to 4 choices, - [ ] lines; it has 1`.
