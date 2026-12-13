import re
AXIS = re.compile(r"\b([0-9a-fA-F]{4})\*?\s*:\s*value\s+(-?\d+),\s*min\s+(-?\d+),\s*max\s+(-?\d+),\s*fuzz\s+(-?\d+),\s*flat\s+(-?\d+),\s*resolution\s+(-?\d+)")

dumps = {
"backtap_synaptics_hex": """
add device 7: /dev/input/event1
 name: "synaptics_dsx"
 events:
 KEY (0001): 008f 0145 014a
 ABS (0003): 0000 : value 0, min 0, max 1079, fuzz 0, flat 0, resolution 0
 0001 : value 0, min 0, max 2159, fuzz 0, flat 0, resolution 0
 002f : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
 0030 : value 0, min 0, max 255, fuzz 0, flat 0, resolution 0
 0031 : value 0, min 0, max 255, fuzz 0, flat 0, resolution 0
 0035 : value 0, min 0, max 1079, fuzz 0, flat 0, resolution 0
 0036 : value 0, min 0, max 2159, fuzz 0, flat 0, resolution 0
 0039 : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
 003a : value 0, min 0, max 255, fuzz 0, flat 0, resolution 0
 input props:
 INPUT_PROP_DIRECT
""",
"key_pressed": """
add device 1: /dev/input/event2
 name: "x"
 events:
 KEY (0001): 014a*
 ABS (0003): 0000 : value 0, min 0, max 1079, fuzz 0, flat 0, resolution 0
""",
"next_axis_same_line_no_labels": """
add device 1: /dev/input/event2
 name: "x"
 events:
 ABS (0003): 0000 : value 0, min 0, max 1079, fuzz 0, flat 0, resolution 0
 0001 : value 0, min 0, max 2339, fuzz 0, flat 0, resolution 0
""",
"negative_value_axis": """
add device 1: /dev/input/event2
 name: "x"
 events:
 ABS (0003): 0000 : value 0, min 0, max 1079, fuzz 0, flat 0, resolution 0
 0034 : value 0, min -90, max 90, fuzz 0, flat 0, resolution 0
""",
}
for name, text in dumps.items():
    codes = [m.group(1) for m in AXIS.finditer(text)]
    print(name, "->", codes, "duplicates:", len(codes) != len(set(codes)))
    for m in AXIS.finditer(text):
        code, val, mn, mx, fz, fl, rs = m.groups()
        if int(mx) < int(mn): print("   INVERTED:", code, mn, mx)
