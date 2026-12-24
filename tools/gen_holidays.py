#!/usr/bin/env python3
"""Writes server/src/calendar/holidays.tsv: every country's national public holidays.

The dates come from the `holidays` package (MIT, https://github.com/vacanza/holidays),
the countries' names from CLDR through Babel. Only holidays kept in the whole
country are listed, not a region's own. Run it again for newer dates (laws
change, and moon-based holidays are estimates until they're announced), then
build the server: calendars already added pick the new dates up by themselves.

    pip install holidays==0.111 babel && python3 tools/gen_holidays.py

The file: a comment naming its version, then for each country a line
"@CODE<tab>Name" and a line per holiday, "Name<tab>YYMMDD YYMMDD ...".
"""
import pathlib
import unicodedata

import holidays
from babel import Locale
from holidays.utils import list_supported_countries

YEARS = range(2025, 2041)
OUT = pathlib.Path(__file__).resolve().parent.parent / "server/src/calendar/holidays.tsv"


def dates(code):
    """The country's holidays by name, each with its days in order."""
    languages = getattr(holidays, code).supported_languages
    language = "en_US" if "en_US" in languages else None
    named = {}
    for day, _ in sorted(holidays.country_holidays(code, years=YEARS, language=language).items()):
        for name in holidays.country_holidays(code, years=day.year, language=language).get_list(day):
            named.setdefault(name.strip(), []).append(day)
    return named


def plain(name):
    """Without accents, so Åland sorts under A."""
    return "".join(c for c in unicodedata.normalize("NFD", name) if not unicodedata.combining(c)).lower()


def main():
    territories = Locale("en").territories
    countries = []
    for code in list_supported_countries(include_aliases=False):
        named = dates(code)
        # A place with nothing in most years (Antarctica, say) has no calendar to offer.
        if len({d.year for days in named.values() for d in days}) < len(YEARS) / 2:
            print("left out:", code)
            continue
        countries.append((territories[code], code, named))
    lines = [f"# holidays {holidays.__version__}, {YEARS[0]}-{YEARS[-1]}, written by tools/gen_holidays.py"]
    for name, code, named in sorted(countries, key=lambda c: plain(c[0])):
        lines.append(f"@{code}\t{name}")
        for title, days in sorted(named.items(), key=lambda n: (n[1][0], n[0])):
            assert "\t" not in title and "\n" not in title and title[0] not in "@#", title
            lines.append(title + "\t" + " ".join(f"{d:%y%m%d}" for d in days))
    OUT.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(len(countries), "countries,", OUT.stat().st_size, "bytes")


if __name__ == "__main__":
    main()
