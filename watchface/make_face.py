#!/usr/bin/env python3
"""Generate the "JSON" watchface for Mi Band 9 (192x490) as a Mi Create project.

Build:  python3 make_face.py
Pack:   python3 <miband9-face-packer>/pack_face.py build navil-json.face --id 920260001
"""
import argparse
from pathlib import Path
import xml.etree.ElementTree as ET
from PIL import Image, ImageDraw, ImageFont

W, H = 192, 490
OUT = Path(__file__).parent / 'build'
FONT_CANDIDATES = {
    'Bold': [
        '/usr/share/fonts/TTF/Hack-Bold.ttf',
        '/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Bold.ttf',
        '/usr/share/fonts/liberation/LiberationMono-Bold.ttf',
    ],
    'Regular': [
        '/usr/share/fonts/TTF/Hack-Regular.ttf',
        '/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf',
        '/usr/share/fonts/liberation/LiberationMono-Regular.ttf',
    ],
}
FONT_OVERRIDE = None
BLUE, WHITE, GREEN, CYAN = '#38bdf8', '#f4f4f5', '#4ade80', '#22d3ee'
ORANGE, GREY, RED = '#fb923c', '#a1a1aa', '#f87171'

# Band 9 data sources (Mi Create src/data/sources.json, "xiaomi_band_9").
HOUR, MINUTE, SECOND_LOW, DAY, WEEKDAY, MONTH = '0811', '1011', '1911', '1812', '2012', '1012'
HEART, STEPS, CALORIE, STAND, BATTERY = '0822', '0821', '0823', '0824', '0841'

DAYS = ['SUN', 'MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT']
MONTHS = ['JAN', 'FEB', 'MAR', 'APR', 'MEI', 'JUN', 'JUL', 'AGU', 'SEP', 'OKT', 'NOV', 'DES']
DIGIT_CHARS = '0123456789-'


def font(size, style='Bold'):
    if FONT_OVERRIDE:
        return ImageFont.truetype(FONT_OVERRIDE.format(style), size)
    for path in FONT_CANDIDATES[style]:
        if Path(path).is_file():
            return ImageFont.truetype(path, size)
    raise FileNotFoundError(f'No suitable {style} monospace font found in: {FONT_CANDIDATES[style]}')


def init_project(title='Navil JSON'):
    root = ET.Element('FaceProject', DeviceType='366', Id='920260001')
    screen = ET.SubElement(root, 'Screen', Title=title, Bitmap='preview.png')
    common = dict(Alpha='255', Visible_Src='0')
    ET.SubElement(screen, 'Widget', Shape='30', Name='background', Bitmap='background.png',
                  X='0', Y='0', Width=str(W), Height=str(H), **common)
    return root, screen, common


def glyph(text, size, color, width, height):
    im = Image.new('RGBA', (width, height))
    ImageDraw.Draw(im).text((width / 2, height / 2), text, font=font(size), fill=color, anchor='mm')
    return im


def date_row(screen, preview, images, color, y=108):
    """Add "WED, 23 DES" to a screen: weekday list, day digits, month-name list."""
    common = dict(Alpha='255', Visible_Src='0')

    def image_list(name, source, labels, x, width, demo):
        entries = []
        for index, label in labels:
            glyph(label, 20, color, width, 26).save(images / f'{name}_{index}.png')
            entries.append(f'({index}):{name}_{index}.png')
        ET.SubElement(screen, 'Widget', Shape='31', Name=name, X=str(x), Y=str(y), Width=str(width),
                      Height='26', BitmapList='|'.join(entries), Index_Src=source, **common)
        preview.alpha_composite(glyph(demo, 20, color, width, 26), (x, y))

    image_list('weekday', WEEKDAY, [(i, f'{d},') for i, d in enumerate(DAYS)], 32, 48, 'WED,')
    names = [f'day_{i}.png' for i in range(11)]
    for filename, c in zip(names, '0123456789-'):
        glyph(c, 20, color, 13, 26).save(images / filename)
    ET.SubElement(screen, 'Widget', Shape='32', Name='day', X='90', Y=str(y), Width='26', Height='26',
                  BitmapList='|'.join(names), Value_Src=DAY, Digits='2', Alignment='0',
                  Blanking='0', Spacing='0', **common)
    for i, c in enumerate('23'):
        preview.alpha_composite(glyph(c, 20, color, 13, 26), (90 + i * 13, y))
    image_list('month', MONTH, list(enumerate(MONTHS, 1)), 124, 36, 'DES')


def main():
    images = OUT / 'images'
    images.mkdir(parents=True, exist_ok=True)

    bg = Image.new('RGBA', (W, H), 'black')
    draw = ImageDraw.Draw(bg)

    def text(x, y, parts, size=19, style='Bold'):
        for value, color in parts:
            draw.text((x, y), value, font=font(size, style), fill=color, anchor='ls')
            x += draw.textlength(value, font=font(size, style))
        return x

    prompt = [('root@miband9', GREEN), (' : ', WHITE), ('~', BLUE), ('$ ', WHITE)]
    draw.ellipse((92, 55, 100, 63), fill=RED)          # top colon dot
    draw.ellipse((92, 81, 100, 89), fill=BLUE)
    text(8, 178, prompt, 15, 'Bold')
    text(8, 196, [('node stats.js', WHITE)], 15, 'Bold')
    text(10, 216, [('{', WHITE)], 18)
    text(16, 232, [('// private info,', GREY)], 13, 'Regular')
    text(16, 245, [('// do NOT share', GREY)], 13, 'Regular')
    text(8, 265, [('"', CYAN), ('stats', GREEN), ('"', CYAN), (': ', WHITE), ('{', WHITE)], 16)
    for y, key in ((285, 'heart'), (305, 'steps'), (325, 'calorie'), (345, 'stand')):
        text(18, y, [('"', CYAN), (key, GREEN), ('"', CYAN), (':', WHITE)], 16)
    for y in (285, 305, 325):
        text(178, y, [(',', WHITE)], 16)
    text(8, 365, [('},', WHITE)], 16)
    text(8, 385, [('"', CYAN), ('batt', GREEN), ('"', CYAN), (':', WHITE)], 16)
    text(10, 406, [('}', WHITE)], 18)
    cursor_x = round(text(10, 424, prompt, 15, 'Bold'))
    bg.save(images / 'background.png')

    root, screen, common = init_project()
    preview = bg.copy()

    def digit_set(prefix, size, color, width, height):
        frames = [glyph(c, size, color, width, height) for c in DIGIT_CHARS]
        names = [f'{prefix}_{i}.png' for i in range(len(frames))]
        for name, frame in zip(names, frames):
            frame.save(images / name)
        return names, frames

    large = digit_set('time', 60, BLUE, 38, 60)
    value = digit_set('value', 16, ORANGE, 11, 18)

    # align: 0 = left, 2 = right. zeros: keep leading zeros.
    def number(name, source, glyphs, x, y, digits, demo, align=0, zeros=True):
        names, frames = glyphs
        width, height = frames[0].size
        ET.SubElement(screen, 'Widget', Shape='32', Name=name, X=str(x), Y=str(y),
                      Width=str(width * digits), Height=str(height), BitmapList='|'.join(names),
                      Value_Src=source, Digits=str(digits), Alignment=str(align),
                      Blanking='0' if zeros else '1', Spacing='0', **common)
        start = x + (digits - len(demo)) * width if align == 2 else x
        for i, c in enumerate(demo):
            idx = DIGIT_CHARS.index(c)
            preview.alpha_composite(frames[idx], (start + i * width, y))

    number('hour', HOUR, large, 10, 42, 2, '08')
    number('minute', MINUTE, large, 106, 42, 2, '53')

    date_row(screen, preview, images, WHITE, y=108)

    for name, source, y, digits, demo in (
        ('heart', HEART, 270, 3, '85'),
        ('steps', STEPS, 290, 5, '2112'),
        ('calorie', CALORIE, 310, 4, '212'),
        ('stand', STAND, 330, 2, '4'),
        ('batt', BATTERY, 370, 3, '82'),
    ):
        number(name, source, value, 176 - 11 * digits, y, digits, demo, align=2, zeros=False)

    cursor_w, cursor_h, cursor_y = 9, 15, 411
    cursor_on = Image.new('RGBA', (cursor_w, cursor_h), WHITE)
    cursor_off = Image.new('RGBA', (cursor_w, cursor_h), (0, 0, 0, 0))
    cursor_on.save(images / 'cursor_on.png')
    cursor_off.save(images / 'cursor_off.png')
    cursor_entries = [f'({i}):cursor_{"on" if i % 2 == 0 else "off"}.png' for i in range(10)]
    ET.SubElement(screen, 'Widget', Shape='31', Name='cursor', X=str(cursor_x), Y=str(cursor_y),
                  Width=str(cursor_w), Height=str(cursor_h), BitmapList='|'.join(cursor_entries),
                  Index_Src=SECOND_LOW, **common)
    preview.alpha_composite(cursor_on, (cursor_x, cursor_y))

    preview.save(images / 'preview.png')
    ET.indent(root)
    ET.ElementTree(root).write(OUT / 'NavilJson.fprj', encoding='utf-8', xml_declaration=True)


def aod():
    """Always-on screen: dim time and date that wander to avoid burn-in.

    Widgets cannot be moved by a script, so every value is an image list whose frames
    draw the text at a different spot: the minute moves each minute, the hour each hour
    and the date lines each day. They are stacked so their offsets need not agree.
    """
    images = OUT / 'AOD' / 'images'
    images.mkdir(parents=True, exist_ok=True)
    blue, grey = '#1e6f94', '#71717a'
    bg = Image.new('RGBA', (W, H), 'black')
    bg.save(images / 'background.png')

    root, screen, common = init_project()
    preview = bg.copy()

    def wandering(name, source, labels, y, height, size, color, text_width, text_height, demo):
        entries = []
        for index, label in labels:
            # Coprime steps make consecutive values land far apart.
            dx = 8 + index * 37 % (W - text_width - 16)
            dy = index * 29 % (height - text_height)
            frame = Image.new('RGBA', (W, height))
            frame.alpha_composite(glyph(label, size, color, text_width, text_height), (dx, dy))
            frame.save(images / f'{name}_{index}.png')
            entries.append(f'({index}):{name}_{index}.png')
            if index == demo:
                preview.alpha_composite(frame, (0, y))
        ET.SubElement(screen, 'Widget', Shape='31', Name=name, X='0', Y=str(y), Width=str(W),
                      Height=str(height), BitmapList='|'.join(entries), Index_Src=source, **common)

    two_digits = lambda count: [(i, f'{i:02d}') for i in range(count)]
    wandering('hour', HOUR, two_digits(24), 20, 130, 60, blue, 76, 60, 8)
    wandering('minute', MINUTE, two_digits(60), 160, 130, 60, blue, 76, 60, 53)
    wandering('weekday', WEEKDAY, list(enumerate(DAYS)), 300, 50, 20, grey, 48, 26, 3)
    wandering('day', DAY, [(i, str(i)) for i in range(1, 32)], 355, 50, 20, grey, 48, 26, 23)
    wandering('month', MONTH, list(enumerate(MONTHS, 1)), 410, 50, 20, grey, 48, 26, 12)

    preview.save(images / 'preview.png')
    ET.indent(root)
    ET.ElementTree(root).write(OUT / 'AOD' / 'NavilJsonAod.fprj', encoding='utf-8', xml_declaration=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description='Generate Mi Band 9 JSON watchface project.')
    parser.add_argument('--font', help='Font path template with {} placeholder for Bold/Regular.')
    args = parser.parse_args()
    FONT_OVERRIDE = args.font
    main()
    aod()
