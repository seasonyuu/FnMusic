`automix-reference.csv` contains numeric outputs, not upstream source, from
SPlayer-Next revision `ae4d3255de854ed36e8eeaa447d03f0aa0589cd2`:
`electron/main/services/automix/{planner,arrangement,vocals,features,beats}.ts`.

The 36 inputs are generated independently in `AutoMixReferenceTest`: twelve
period/entry/chroma/downbeat combinations, each with silent, continuous, and
fragmented vocal activity. Every profile has 400 RMS cells at 0.2, one-hot chroma,
a 40 s grid and a boundary 30 s into the window. Outgoing starts at 80 s; incoming
starts at zero. The CSV's first six fields specify each input. Remaining fields
are the reference candidate/refined plan, acceptance, two vocal-loss values and
sixteen envelope endpoints. A null candidate has no subsequent fields.

The reference was executed with Node's TypeScript stripping in ignored build
scratch space. Production reference code is neither vendored nor required to run
these fixture tests. Changing algorithm semantics requires deliberately reviewing
and regenerating the expected numeric outputs against a newly pinned reference.
