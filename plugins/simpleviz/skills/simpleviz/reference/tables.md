# Tables and charts

Tables that calculate and charts, both written in an md file. SKILL.md
covers md files themselves; read this before writing or changing a formula,
a `simpleviz-table` block or a chart.

## Contents
- Tables: formulas, ranges, formatting, data files
- Charts: of a table, of a data file alone

## Tables

A GitHub table in an md file calculates: a body cell starting with `=(`
is a formula, plain Clojure; the page shows its result, the formula on
hover. A ```` ```simpleviz-table ```` block right above the table
formats its cells, and the page hides it.

````markdown
```simpleviz-table
[:b] (fn [v _] (if (> v 500) {:color "red" :text (str v " €")} (str v " €")))
```

| service | cost |
|---------|-----:|
| compute | 620  |
| storage | 140  |
| total   | =(sum :b) |
````

- Columns are letters (`:a` … `:z`, `:aa`), rows the body rows from 1.
  A range is a column, then no row (all of it), one row, or a first and
  a last row, flat: `(sum :a 4 8 :b 1 4)`. `sum`, `avg`, `count`, `min`,
  `max` and `table` (the values, a vector) take ranges and count only the
  numbers. Formula cells are in no range, so a totals row can sum its
  column. Everything else is plain Clojure: `(format "%.2f" (avg :b))`.
- A cell's value is its number, else its text. The block's pairs are a
  range and a fn, run top to bottom on each covered cell's value (a
  formula's result too) and its place `{:row :col :raw}`; a fn may take
  only the value. A string or number returned is what the cell shows and
  what the next fn gets; a map colours it (`:color`, `:background`,
  `:border`; `:text` replaces the value). Formulas see the plain values.
- Over a data file: the block starts with `>> [sales](data/sales.csv)`
  (`.csv`, `.jsonl`, `.json` or `.edn`; relative to the md file), then
  for json, jsonl and edn `>> [:item :qty [:price :net]]`, its fields (a
  csv's header names them; fields pick by name, `>> ["item" "qty"]`).
  Formulas then address the data: columns the fields in order, rows the
  records; `(rows)` is every record as a map `{:a "tea" :b 2}`. No record
  shows by itself — each cell you want is a formula:

  ````markdown
  ```simpleviz-table
  >> [invoices](invoices.csv)
  ```

  | what     | value |
  |----------|------:|
  | invoices | =(count (rows)) |
  | total    | =(sum :c) |
  ````

- Formulas run in a sandbox (SCI: no files, network or interop), a
  second each. A failing formula shows its error in its cell.
  `simpleviz check` does not run formulas: serve the file and look, or
  read the cells in the page.

## Charts

A ```` ```simpleviz-chart-table ```` block right below a table shows the
table as a chart; the page hides the table behind a Table button. A
```` ```simpleviz-chart ```` block charts a data file without a table.

````markdown
| quarter | tea | coffee |
|---------|----:|-------:|
| Q1      | 120 | 80     |
| Q2      | 140 | 95     |
| total   | =(sum :b) | =(sum :c) |

```simpleviz-chart-table
{:kind :bar :x :a :y [:b :c] :rows [1 2] :title "Sales"}
```

```simpleviz-chart
>> [the sales](sales.csv)
>> ["units" "price"]
{:kind :scatter :x :a :y [:b]}
```
````

- The map: `:kind` `:bar`, `:line` or `:scatter`; `:x` one column, `:y`
  one (`:b`) or a vector (`[:b :c]`, a series each); `:rows [from to]`
  the body rows to chart (leave out a totals row); `:stack true` and
  `:horizontal true` for bars; `:title`. Any other key is an error.
- Of a table: `:a` is its first column (usually the labels), rows its
  body rows from 1. A formula is charted by its number, not its
  formatted text; a table over a data file is charted by the cells it
  shows, not the file's records. One chart block per table, after it
  (blank lines allowed, nothing else); for a second chart, repeat the
  table.
- Alone: the first lines are a table block's data lines, `>>` the data,
  then `>>` its fields, required here: their order makes the letters,
  and they may pick a subset. Each record is a row; the chart doesn't
  group or sum — sum in a table and chart that. A line or scatter whose
  x values are all numbers gets a numeric axis, else evenly spaced
  categories.
- A PDF has no Table button: it shows the chart only. For the numbers
  too, keep the table alone on the slide and put the chart, in its own
  md file, beside it: `> [the chart](cost-chart.md)`.
- `simpleviz check` warns about a chart block not right below a table,
  a map that doesn't read or names a column or row that isn't there,
  and data that can't be read. It runs no formulas.
