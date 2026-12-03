#!/usr/bin/env python3
"""Generate Android vector drawables from the shapes in design/brainstorm-01.pdf.

The path data below is copied verbatim from the PDF's content stream (PDF
units, y axis pointing up). Each drawable re-centres a shape and flips it into
Android's y-down vector space, so the app uses the exact brainstorm geometry.

Run from the repository root:  python3 tools/gen_drawables.py
"""
import re
from pathlib import Path

RES = Path(__file__).resolve().parent.parent / "android/app/src/main/res/drawable"

# --- Shapes from the brainstorm (PDF coordinates) -------------------------

# Dock icons. All of them sit on one row whose vertical centre is y = 37.59.
ROW_Y = 37.588

NUO_FACE = """
243.515 52.2724 m
251.62 52.2724 258.199 45.6925 258.199 37.588 c
258.199 29.4835 251.62 22.9037 243.515 22.9037 c
235.411 22.9037 228.831 29.4835 228.831 37.588 c
228.831 45.6925 235.411 52.2724 243.515 52.2724 c
h
243.715 44.0472 m
243.192 41.9056 243.328 38.476 y
243.373 37.4527 244.241 36.6587 245.264 36.7041 c
246.287 36.7495 247.081 37.6172 247.036 38.6405 c
246.896 41.4275 247.321 43.1667 v
247.564 44.1618 246.953 45.167 245.958 45.4099 c
244.963 45.6529 243.958 45.0423 243.715 44.0472 c
h
236.821 44.3428 m
236.814 44.3203 236.808 44.2976 236.801 44.2747 c
236.287 42.4008 236.327 39.3441 236.35 38.6343 c
236.383 37.6105 237.24 36.806 238.264 36.8389 c
239.288 36.8718 240.093 37.7297 240.06 38.7535 c
240.041 39.3241 239.967 41.7847 240.381 43.2913 c
240.39 43.326 l
240.671 44.3112 240.099 45.3388 239.114 45.6194 c
238.129 45.9 237.101 45.328 236.821 44.3428 c
h
"""
NUO_FACE_CX = 243.515

HOME = """
171.512 26.2644 m
171.511 25.8696 171.668 25.4909 171.947 25.2117 c
172.227 24.9325 172.605 24.7756 173 24.7756 c
174.723 24.7756 177.544 24.7756 179.267 24.7756 c
179.661 24.7756 180.04 24.9324 180.319 25.2116 c
180.598 25.4908 180.755 25.8694 180.755 26.2643 c
180.755 28.0762 180.755 31.1875 180.755 33.5591 c
180.755 34.4162 181.096 35.2383 181.702 35.8444 c
182.308 36.4504 183.13 36.7909 183.987 36.7909 c
184.844 36.7909 185.667 36.4504 186.273 35.8444 c
186.879 35.2383 187.219 34.4162 187.219 33.5591 c
187.219 31.1875 187.219 28.0762 187.219 26.2643 c
187.219 25.8694 187.376 25.4908 187.655 25.2116 c
187.934 24.9324 188.313 24.7756 188.708 24.7756 c
190.383 24.7756 193.089 24.7756 194.763 24.7756 c
195.584 24.7756 196.25 25.4401 196.252 26.2611 c
196.259 29.5318 196.276 37.3045 196.282 40.3231 c
196.284 41.0984 195.929 41.8313 195.319 42.3102 c
193.335 43.8681 188.766 47.4569 186.096 49.5541 c
184.893 50.4983 183.204 50.5084 181.991 49.5787 c
179.257 47.4841 174.54 43.8705 172.5 42.3078 c
171.878 41.8311 171.513 41.0918 171.513 40.3078 c
171.513 37.2794 171.512 29.5316 171.512 26.2644 c
h
"""
HOME_CX = (171.511 + 196.284) / 2

HEART = """
305.182 25.543 m
307.325 27.4194 310.75 30.0915 315.301 35.579 c
319.207 40.2889 316.338 46.3454 315.09 47.5874 c
314.446 48.2292 312.559 50.1469 309.34 50.1469 c
307.01 50.1469 305.052 48.8571 304.149 48.1452 c
303.828 47.8892 303.378 47.8728 303.04 48.1048 c
302.072 48.7597 300.006 49.9586 297.779 49.9993 c
294.877 50.0524 292.462 49.0068 290.936 45.9366 c
288.654 41.3426 291.226 36.4977 292.361 34.8179 c
295.667 29.9268 300.711 26.6328 301.959 25.5519 c
302.708 24.9023 304.644 25.0715 305.182 25.543 c
h
"""
HEART_CX = (289.9 + 317.95) / 2

EURO = """
363.228 24.7756 m
361.443 24.7756 359.822 25.0998 358.365 25.7482 c
356.909 26.3872 355.645 27.2892 354.574 28.4544 c
353.512 29.6196 352.694 30.9728 352.121 32.5139 c
351.557 34.0549 351.275 35.7088 351.275 37.4754 c
351.275 39.2419 351.557 40.8958 352.121 42.4369 c
352.694 43.9685 353.512 45.3076 354.574 46.454 c
355.626 47.6098 356.885 48.5119 358.351 49.1602 c
359.808 49.818 361.424 50.1469 363.2 50.1469 c
365.051 50.1469 366.658 49.8133 368.021 49.1462 c
369.172 48.5943 370.237 47.8705 371.216 46.9747 c
371.363 46.8385 371.448 46.648 371.45 46.4475 c
371.453 46.2471 371.374 46.0543 371.231 45.9139 c
370.702 45.3929 369.897 44.6034 369.369 44.0859 c
369.083 43.8055 368.626 43.8059 368.34 44.0867 c
367.743 44.6711 367.073 45.1388 366.332 45.4922 c
365.382 45.9462 364.268 46.1732 362.992 46.1732 c
361.441 46.1732 360.088 45.8006 358.931 45.0553 c
357.775 44.3186 356.879 43.2949 356.246 41.9843 c
355.62 40.6736 355.308 39.1702 355.308 37.4741 c
355.308 35.7694 355.629 34.2617 356.271 32.9511 c
356.914 31.6405 357.817 30.6125 358.983 29.8672 c
360.156 29.122 361.548 28.7493 363.159 28.7493 c
364.435 28.7493 365.549 28.9806 366.499 29.4432 c
367.238 29.8092 367.904 30.2838 368.498 30.8669 c
368.781 31.1489 369.238 31.1515 369.524 30.8727 c
370.059 30.3568 370.871 29.5654 371.404 29.0466 c
371.547 28.9069 371.627 28.7148 371.626 28.5146 c
371.624 28.3144 371.541 28.1235 371.395 27.9862 c
370.412 27.0746 369.32 26.3374 368.119 25.7764 c
366.691 25.1092 365.061 24.7756 363.228 24.7756 c
h
349.76 38.6826 m
349.386 38.6826 349.082 38.9859 349.082 39.3599 c
349.082 39.8706 349.082 40.5681 349.082 41.0788 c
349.082 41.2584 349.154 41.4307 349.281 41.5577 c
349.408 41.6847 349.58 41.7561 349.76 41.7561 c
366.183 41.7561 l
366.285 41.7561 366.38 41.7064 366.438 41.623 c
366.497 41.5397 366.511 41.4331 366.476 41.3375 c
366.232 40.6691 365.763 39.3857 365.582 38.8875 c
365.537 38.7645 365.42 38.6826 365.289 38.6826 c
363.601 38.6826 352.615 38.6826 349.76 38.6826 c
h
349.76 33.1664 m
349.58 33.1664 349.408 33.2378 349.281 33.3648 c
349.154 33.4918 349.082 33.6641 349.082 33.8437 c
349.082 34.3544 349.082 35.0519 349.082 35.5626 c
349.082 35.7422 349.154 35.9145 349.281 36.0415 c
349.408 36.1685 349.58 36.2399 349.76 36.2399 c
364.729 36.2399 l
364.831 36.2399 364.927 36.19 364.985 36.1063 c
365.043 36.0226 365.057 35.9157 365.022 35.8201 c
364.774 35.1509 364.3 33.8672 364.116 33.3701 c
364.071 33.2477 363.954 33.1664 363.824 33.1664 c
362.239 33.1664 352.44 33.1664 349.76 33.1664 c
h
"""
EURO_CX = (349.082 + 371.626) / 2

# The big Nuo ball: a circle plus two round-capped strokes for the eyes.
BALL_CX, BALL_CY, BALL_R = 74.0759, 408.952, 39.1638
EYE_STROKE = 9.9
EYES = [
    """79.4171 425.004 m
    78.1535 419.829 78.5213 411.539 y""",
    """60.9817 425.611 m
    60.9688 425.566 60.956 425.52 60.9434 425.474 c
    59.7048 420.966 59.8579 413.609 59.9127 411.901 c""",
]

PINK = "#FFFFB2DF"
EYE_TEAL = "#FF006574"

# --- PDF path -> Android pathData ------------------------------------------

def convert(pdf_path, cx, cy, scale, ox, oy):
    """Map a PDF path to pathData, with (cx, cy) landing on (ox, oy)."""
    def pt(x, y):
        return (ox + (x - cx) * scale, oy - (y - cy) * scale)

    def f(p):
        return f"{p[0]:.3f},{p[1]:.3f}"

    out, cur = [], None
    for line in pdf_path.strip().splitlines():
        parts = line.split()
        if not parts:
            continue
        op, nums = parts[-1], [float(n) for n in parts[:-1]]
        if op == "m":
            cur = (nums[0], nums[1]); out.append("M" + f(pt(*cur)))
        elif op == "l":
            cur = (nums[0], nums[1]); out.append("L" + f(pt(*cur)))
        elif op == "c":
            a, b, cur = nums[0:2], nums[2:4], (nums[4], nums[5])
            out.append("C" + " ".join(f(pt(*p)) for p in (a, b, cur)))
        elif op == "v":  # first control point = current point
            b, end = nums[0:2], (nums[2], nums[3])
            out.append("C" + " ".join(f(pt(*p)) for p in (cur, b, end))); cur = end
        elif op == "y":  # second control point = end point
            a, end = nums[0:2], (nums[2], nums[3])
            out.append("C" + " ".join(f(pt(*p)) for p in (a, end, end))); cur = end
        elif op == "h":
            out.append("Z")
        else:
            raise ValueError(op)
    return " ".join(out)


def circle(ox, oy, r):
    return (f"M{ox - r:.3f},{oy:.3f} a{r:.3f},{r:.3f} 0 1,0 {2 * r:.3f},0 "
            f"a{r:.3f},{r:.3f} 0 1,0 {-2 * r:.3f},0 Z")


def vector(size_dp, viewport, body, comment):
    return f"""<?xml version="1.0" encoding="utf-8"?>
<!-- {comment}
     Generated by tools/gen_drawables.py from design/brainstorm-01.pdf. Do not edit by hand. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="{size_dp}dp"
    android:height="{size_dp}dp"
    android:viewportWidth="{viewport}"
    android:viewportHeight="{viewport}">
{body}</vector>
"""


def fill_path(data, color="#FF000000", evenodd=False):
    rule = '\n        android:fillType="evenOdd"' if evenodd else ""
    return f"""    <path
        android:fillColor="{color}"{rule}
        android:pathData="{data}" />
"""


def eye_paths(cx, cy, scale, ox, oy, color):
    return "".join(f"""    <path
        android:strokeColor="{color}"
        android:strokeWidth="{EYE_STROKE * scale:.3f}"
        android:strokeLineCap="round"
        android:strokeLineJoin="round"
        android:pathData="{convert(e, cx, cy, scale, ox, oy)}" />
""" for e in EYES)


def write(name, text):
    (RES / f"{name}.xml").write_text(text)
    print("wrote", name)


# --- Dock icons ------------------------------------------------------------
# PDF points map to dp at 0.86, the ratio of the 480 pt brainstorm canvas to a
# typical 412 dp wide phone. Every icon shares one 30 pt box (about 26 dp) so
# their relative sizes and the shared baseline stay exactly as drawn.
BOX = 30.0
ICON_DP = 26
for name, data, cx, evenodd in [
    ("ic_tab_home", HOME, HOME_CX, True),
    ("ic_tab_nuo", NUO_FACE, NUO_FACE_CX, True),
    ("ic_tab_health", HEART, HEART_CX, True),
    ("ic_tab_finance", EURO, EURO_CX, False),
]:
    write(name, vector(ICON_DP, BOX, fill_path(convert(data, cx, ROW_Y, 1.0, BOX / 2, BOX / 2),
                                                evenodd=evenodd),
                       "Dock icon. Tinted at runtime."))

# --- The Nuo mark (pink ball with eyes) for use inside the app --------------
V = 100.0
s = 48.0 / BALL_R
write("nuo_mark", vector(96, V,
                         fill_path(circle(50, 50, 48), PINK) +
                         eye_paths(BALL_CX, BALL_CY, s, 50, 50, EYE_TEAL),
                         "Nuo, the pink ball."))

# --- Launcher icon (adaptive, 108 dp canvas, 72 dp visible) ----------------
# Background layer is solid pink, so with a circular mask the whole icon *is*
# the ball. Foreground layer carries only the eyes, scaled so the ball's
# radius maps to the 36 dp radius of the visible area.
s = 36.0 / BALL_R
write("ic_launcher_foreground", vector(108, 108,
                                       eye_paths(BALL_CX, BALL_CY, s, 54, 54, EYE_TEAL),
                                       "Launcher foreground: Nuo's eyes."))
write("ic_launcher_background", vector(108, 108,
                                       fill_path("M0,0h108v108h-108z", PINK),
                                       "Launcher background: Nuo pink."))
# Monochrome layer for themed icons: the dock face (circle with eye cut-outs),
# sized to sit inside the 66 dp safe zone.
s = 44.0 / (2 * 14.684)
write("ic_launcher_monochrome", vector(108, 108,
                                       fill_path(convert(NUO_FACE, NUO_FACE_CX, ROW_Y, s, 54, 54),
                                                 evenodd=True),
                                       "Launcher monochrome (themed icons): Nuo face."))

# --- Splash screen icon ----------------------------------------------------
# Android 12+ splash icon: 108 dp canvas whose inner 72 dp circle is visible.
# The ball sits at radius 24 (about 128 dp across on screen), so it reads as
# a calm mark rather than filling the whole splash circle.
s = 24.0 / BALL_R
write("splash_icon", vector(108, 108,
                            fill_path(circle(54, 54, 24), PINK) +
                            eye_paths(BALL_CX, BALL_CY, s, 54, 54, EYE_TEAL),
                            "Splash screen icon: Nuo."))
