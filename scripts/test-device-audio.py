#!/usr/bin/env python3
"""Run the debug APK's quiet speaker test. Never tap the microphone control."""
import re
import subprocess as sp
import time
from xml.etree import ElementTree

package = 'org.cutefish.android'

def adb(*args):
    return sp.check_output(['adb', *args], text=True, timeout=12)

pid = adb('shell', 'pidof', package).strip()
assert pid.isdigit()
xml = adb('exec-out', 'uiautomator', 'dump', '/dev/tty').split('</hierarchy>')[0]
tree = ElementTree.fromstring(xml + '</hierarchy>')
button, = [node for node in tree.iter('node') if node.get('package') == package
           and node.get('text') == 'Probar audio · tono breve' and node.get('enabled') == 'true']
x, y, right, bottom = map(int, re.findall(r'\d+', button.get('bounds')))

def logs():
    return adb('logcat', '-d', '--pid='+pid, '-s', 'Cutefish:I', 'AndroidRuntime:E')

before = logs()
assert package in next(line for line in adb('shell', 'dumpsys', 'window').splitlines()
                       if 'mCurrentFocus=' in line)
adb('shell', 'input', 'tap', str((x+right)//2), str((y+bottom)//2))
deadline = time.monotonic() + 8
while time.monotonic() < deadline:
    output = logs().removeprefix(before)
    assert 'FATAL EXCEPTION' not in output and 'AAudio input' not in output, output
    if 'Surface PixelCopy: true' in output:
        assert re.search(r'AAudio output S16LE \d+ Hz x2', output), output
        assert int(re.search(r'AAudio consumed (\d+) frames', output)[1]) >= 9600, output
        print(output)
        break
    time.sleep(.1)
else:
    raise RuntimeError(output)
