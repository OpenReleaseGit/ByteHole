Title rules for search results. Every *.rules file in this folder (listed in "index") is read at start.

One rule per line:

    cue | cue | ...  ->  type / sub / tags / platforms

  cue        Words as they appear in a title, matched whole and without regard to case. A space also matches
             a dot, a dash or an underscore ("web dl" finds WEB-DL and WEB.DL). Start a cue with "re:" to write
             a regular expression instead.
  type       video, audio, game, software, system, book or data. Empty when the cue says nothing about it.
             End it with "!" when the cue settles the matter ("vst3" is always software); without it the cue
             is a vote that counts when nothing stronger is known.
  sub        The kind within the type, by its name in the app: Movie, TV series, Anime, Documentary, Course,
             Album, Discography, Live music, Audiobook, Soundtrack, Podcast, Sample pack, Game, Software,
             Audio plugin, OS, eBook, Comic, Manga, Paper, Magazine, Dataset, Archive.
  tags       Short facts shown on the result and usable as filters, separated by commas.
  platforms  windows, macos, linux, android, ios, bsd, switch, playstation, xbox, retro, joined with "+"
             when the cue names several ("win/mac" is windows+macos, and the result is listed under both).
             End with "?" when the cue only suggests a platform: "x64" means Windows unless the title
             names another one.

Lines starting with "#" are notes. Earlier files and earlier lines win when two settle the type differently.
