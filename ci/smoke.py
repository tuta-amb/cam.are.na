"""Disposable emulator. Prod opens sign-in; the isolated preview package drives fixture media only."""
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

APK = Path('app/build/outputs/apk/smoke/app-smoke.apk')
PKG = 'lol.stag.camarena'
DEST = Path('screens')
DEST.mkdir(exist_ok=True)


def adb(*args):
    return subprocess.run(('adb', *args), check=True, timeout=30, capture_output=True).stdout


def nodes():
    try:
        adb('shell', 'uiautomator', 'dump', '/sdcard/cam-ui.xml')
        return list(ET.fromstring(adb('exec-out', 'cat', '/sdcard/cam-ui.xml')).iter('node'))
    except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
        return []


def point(n):
    x1, y1, x2, y2 = (int(i) for i in re.findall(r'\d+', n.get('bounds')))
    return (x1+x2)//2, (y1+y2)//2


def node(*labels):
    for _ in range(16):
        ns = nodes()
        for n in ns:
            if n.get('text') in labels or n.get('content-desc') in labels:
                return n
        if any("isn't responding" in n.get('text','') for n in ns):
            wait = next((n for n in ns if n.get('text') == 'Wait'), None)
            if wait is not None:
                adb('shell', 'input', 'tap', *map(str,point(wait)))
        time.sleep(.3)
    shot("failure")
    raise AssertionError((labels, [(n.get('text'),n.get('content-desc')) for n in ns]))


def tap(*labels):
    adb('shell', 'input', 'tap', *map(str, point(node(*labels))))


def shot(name):
    image = adb('exec-out', 'screencap', '-p')
    assert image.startswith(b'\x89PNG\r\n\x1a\n')
    (DEST / f'{name}.png').write_bytes(image)


def launch(pkg):
    adb('shell','am','start','-W','-n',f'{pkg}/lol.stag.camarena.MainActivity')


def install_media():
    # Generated pictures only. Re-index the fixture after pushing through ADB.
    renderer = shutil.which('magick') or shutil.which('convert')
    assert renderer, 'ImageMagick is required to render fixture photos'
    for i,(folder, name) in enumerate([('DCIM/Camera','PXL_20261210_104819492.PORTRAIT-01.COVER.jpg'),
        ('DCIM/Camera','PXL_20261210_104819492.PORTRAIT-02.ORIGINAL.jpg'), ('DCIM/Camera','PXL_20261210_104901914.MP.jpg'),
        ('DCIM/Camera','PXL_20261210_104920010.jpg'), ('Pictures/Screenshots','Screenshot_20261210-110000.png'),
        ('Pictures/WhatsApp Images','IMG-20261210-WA0001.jpg'), ('Download','holiday.jpg'), ('DCIM/Camera','PXL_20261209_170208114.jpg')]):
        file = Path('screens') / name
        colors = ['#996d77-#27364c','#b56d42-#203c68','#81b6af-#162f52','#d9cb85-#43583a','#8270b2-#1f263c','#bf9367-#36515a','#a4ac88-#6b6374','#d7aabc-#585962']
        subprocess.run([renderer, '-size', '420x420', f'gradient:{colors[i]}', '-fill', '#ffdfa7',
            '-draw', f'circle {285-i*22},{90+i*12} {321-i*22},{90+i*12}', '-fill', '#173d4d',
            '-draw', f'polygon 0,420 0,{280-i*6} 140,180 245,310 350,{210+i*4} 420,260 420,420', str(file)], check=True)
        target = f'/sdcard/{folder}/{name}'
        adb('shell', f'mkdir -p "/sdcard/{folder}"')
        adb('push', str(file), target)
        adb('shell', f'am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///storage/emulated/0/{folder.replace(" ", "%20")}/{name}"')
        file.unlink()


adb('shell','wm','dismiss-keyguard')
adb('shell','settings','put','global','hide_error_dialogs','1')
if len(sys.argv) == 1:
    adb('install','-r',str(APK))
    launch(PKG)
    node('Sign in with Are.na')
    shot('01-sign-in')
    # The exact path resolves to the cam.are.na activity when the package is explicitly scoped.
    resolution = adb('shell','cmd','package','resolve-activity','--brief','-a','android.intent.action.VIEW','-d',
        'https://tuta-amb.github.io/cam.are.na/oauth-callback','-p',PKG).decode()
    assert 'MainActivity' in resolution, resolution
    for url, should_handle in (
        ('cam.are.na://oauth', True),
        ('cam.are.na://oauth/extra', True),  # manifest dispatches; app then rejects the path
        ('https://tuta-amb.github.io/cam.are.na/', False),
        ('https://tuta-amb.github.io/cam.are.na/oauth-callback.html', False),
    ):
        actual = adb('shell','cmd','package','resolve-activity','--brief','-a','android.intent.action.VIEW','-d',url,'-p',PKG).decode()
        assert ('MainActivity' in actual) == should_handle, (url, actual)
    for url in ('https://tuta-amb.github.io/cam.are.na/oauth-callback?state=unrequested', 'cam.are.na://oauth?state=unrequested'):
        adb('shell','am','start','-W','-a','android.intent.action.VIEW','-d',url,'-p',PKG)
        node('Sign in with Are.na')
else:
    pkg = PKG + '.preview'
    adb('install','-r',str(APK))
    for permission in ('READ_MEDIA_IMAGES','READ_MEDIA_VIDEO','ACCESS_MEDIA_LOCATION','POST_NOTIFICATIONS'):
        adb('shell','pm','grant',pkg,'android.permission.' + permission)
    install_media()
    launch(pkg)
    node('Camera')
    tap('Appearance'); tap('Dark'); node('Black (OLED)')
    switch = next(n for n in nodes() if n.get('class') == 'android.widget.Switch')
    adb('shell', 'input', 'tap', *map(str, point(switch)))
    adb('shell','input','keyevent','4')
    node('Collections'); shot('02-collections')
    tap('All'); node('Date range'); shot('03-all')
    tap('Editions'); node('2 total'); shot('04-editions')
    tap('Collapse editions'); tap('Date range'); node('Previous month'); shot('05-date-range')
    adb('shell','input','keyevent','4')
    labels = ['PXL_20261210_104901914.MP.jpg','PXL_20261210_104920010.jpg']
    for label in labels:
        tap(label)
    tap('Choose channel'); node('Field notes'); shot('06-channel')
    tap('Field notes'); tap('Upload'); node('Uploading'); shot('07-upload')
    node('Open channel'); shot('08-results')
    tap('Delete forever'); node('This can\'t be undone'); shot('09-delete-confirm')
    tap('Cancel')
