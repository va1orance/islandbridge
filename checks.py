"""Small source and packaging checks. Run from the project root."""
from pathlib import Path
from xml.etree import ElementTree
from zipfile import ZipFile

ns = '{http://schemas.android.com/apk/res/android}'
root = ElementTree.parse('AndroidManifest.xml')
app = root.find('application')
assert app.get(ns+'allowBackup') == 'false'
assert app.get(ns+'usesCleartextTraffic') == 'false'
assert {p.get(ns+'name') for p in root.findall('uses-permission')} == {
    'android.permission.' + p for p in (
        'ACCESS_NETWORK_STATE', 'PACKAGE_USAGE_STATS',
        'POST_NOTIFICATIONS', 'POST_PROMOTED_NOTIFICATIONS')}
assert not app.findall('receiver') and not app.findall('provider')
assert {c.get(ns+'name') for c in app if c.get(ns+'exported') == 'true'} == {
    '.MainActivity', '.IslandListenerService'}
assert app.find('service').get(ns+'permission') == 'android.permission.BIND_NOTIFICATION_LISTENER_SERVICE'
with ZipFile('islandbridge.apk') as apk:
    assert 'classes.dex' in apk.namelist()
    assert not any(n.endswith(('.keystore','.jks','.pem','.key')) for n in apk.namelist())
    assert b'TestReceiver' not in apk.read('classes.dex')
print('Manifest and APK checks passed')
