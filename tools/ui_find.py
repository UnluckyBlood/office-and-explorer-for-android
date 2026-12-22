import sys, re, xml.etree.ElementTree as ET
sys.stdout.reconfigure(encoding='utf-8')
tree = ET.parse(sys.argv[1])
needle = sys.argv[2]
idx = int(sys.argv[3]) if len(sys.argv) > 3 else 0
matches = []
for node in tree.iter('node'):
    text = node.attrib.get('text', '') + ' ' + node.attrib.get('content-desc', '')
    if needle.lower() in text.lower():
        m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', node.attrib.get('bounds', ''))
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            matches.append(((x1 + x2) // 2, (y1 + y2) // 2, text.strip()))
if len(matches) > idx:
    print(matches[idx][0], matches[idx][1])
else:
    print("NOTFOUND")
