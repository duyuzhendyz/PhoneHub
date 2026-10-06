# -*- coding: utf-8 -*-
import os, glob
from PIL import Image, ImageDraw
d = r"F:/PhoneHub/demo_build/shots/desktop"
fs = sorted(glob.glob(os.path.join(d, "*.png")))
cols, tw = 4, 430
th = int(tw * 1000 / 1600)
rows = (len(fs) + cols - 1) // cols
sheet = Image.new("RGB", (cols * tw, rows * (th + 20)), (20, 20, 24))
dr = ImageDraw.Draw(sheet)
for i, f in enumerate(fs):
    im = Image.open(f).convert("RGB").resize((tw, th), Image.LANCZOS)
    x, y = (i % cols) * tw, (i // cols) * (th + 20)
    sheet.paste(im, (x, y + 20))
    dr.text((x + 4, y + 4), os.path.basename(f)[:-4], fill=(160, 190, 255))
sheet.save(r"F:/PhoneHub/demo_build/_sheet.png")
print("OK", sheet.size)
