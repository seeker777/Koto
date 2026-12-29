import re

p = 'app/build.gradle'
s = open(p, encoding='utf-8').read()
s2 = re.sub(r"applicationId '[^']+'", "applicationId 'org.skepsun.kototoro.r35'", s, count=1)
assert s2 != s, 'applicationId not found'
s = re.sub(r'versionCode = \d+', 'versionCode = 1500', s2, count=1)
s = re.sub(r"versionName = '[^']+'", "versionName = '2.8.2-r35'", s, count=1)
# benchmark: no .lite suffix (applicationId above is final), stable signing when CI provides keystore
old_bench = """\t\tbenchmark {
\t\t\tinitWith release
\t\t\tapplicationIdSuffix = '.lite'
\t\t\tbuildConfigField 'boolean', 'LAN_SYNC_AVAILABLE', 'false'
\t\t\tsigningConfig = signingConfigs.debug
\t\t\tmatchingFallbacks = ['release']
\t\t}"""
new_bench = """\t\tbenchmark {
\t\t\tinitWith release
\t\t\tbuildConfigField 'boolean', 'LAN_SYNC_AVAILABLE', 'false'
\t\t\tif (project.hasProperty('RELEASE_STORE_FILE')) {
\t\t\t\tsigningConfig = signingConfigs.release
\t\t\t} else {
\t\t\t\tsigningConfig = signingConfigs.debug
\t\t\t}
\t\t\tmatchingFallbacks = ['release']
\t\t}"""
assert old_bench in s, 'benchmark block not found'
s = s.replace(old_bench, new_bench)
open(p, 'w', encoding='utf-8').write(s)
print('identity: org.skepsun.kototoro.r35 vc1500 2.8.2-r35')

# CI resource caps that already built this app
g = 'gradle.properties'
t = open(g, encoding='utf-8').read()
for key, val in [
    ('org.gradle.jvmargs', '-Xmx4g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8'),
    ('kotlin.daemon.jvmargs', '-Xmx4g'),
    ('org.gradle.parallel', 'false'),
    ('org.gradle.workers.max', '2'),
    ('kotlin.incremental', 'false'),
]:
    if re.search(rf'^{re.escape(key)}=', t, re.M):
        t = re.sub(rf'^{re.escape(key)}=.*$', f'{key}={val}', t, flags=re.M)
    else:
        t += f'\n{key}={val}\n'
open(g, 'w', encoding='utf-8').write(t)
print('gradle caps set')
