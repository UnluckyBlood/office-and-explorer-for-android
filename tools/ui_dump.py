import re, sys, xml.etree.ElementTree as ET
sys.stdout.reconfigure(encoding='utf-8')
path = sys.argv[1]
tree = ET.parse(path)
for node in tree.iter('node'):
    text = node.attrib.get('text', '')
    desc = node.attrib.get('content-desc', '')
    cls = node.attrib.get('class', '').split('.')[-1]
    bounds = node.attrib.get('bounds', '')
    clickable = node.attrib.get('clickable', '')
    if text or desc or clickable == 'true':
        print(f"{cls:14} | {text!r:55} | {desc!r:25} | {bounds} | click={clickable}")
