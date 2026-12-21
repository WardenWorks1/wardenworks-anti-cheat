#!/usr/bin/env python3
"""
Makes the Spigot 1.21.x builds. Paper runs the game with Mojang's names, Spigot 1.21.x with its own class names
(EntityPlayer, WorldServer...) and short scrambled member names that change with every release. So every Spigot
version gets its own copy of its version group's build, remapped the same way Spigot's maven plugin does it:
Mojang names -> scrambled (maps-mojang, reversed) -> Spigot class names (maps-spigot).
Spigot 26.x uses Mojang's names like Paper and needs nothing.

Fields and methods the plugin finds by name (platform/Priv.java) get Spigot's name from a small file inside each jar.

First run BuildTools with --remapped for each Spigot version below (puts the mappings and remapped servers in ~/.m2).
Then build the groups (./gradlew --no-daemon jar selftestJar) and run: python3 tools/spigot.py [path to SpecialSource.jar]
Writes build/spigot/impl/<version>-spigot.jar and build/spigot-selftest/impl/<version>-spigot.jar.
"""
import glob
import io
import os
import re
import subprocess
import sys
import tempfile
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
M2 = os.path.expanduser('~/.m2/repository/org/spigotmc')

# Spigot version -> version group (Spigot never made 1.21.2, 1.21.7 or 1.21.9: BuildTools builds the next one)
VERSIONS = {
    '1.21.3': '1.21.3',
    '1.21.4': '1.21.4',
    '1.21.5': '1.21.5',
    '1.21.6': '1.21.8',
    '1.21.8': '1.21.8',
    '1.21.10': '1.21.10',
    '1.21.11': '1.21.11',
}

# Looked up by name at runtime: (Mojang class, member, method parameters or None for a field)
BY_NAME = [
    ('net.minecraft.world.entity.Entity', 'inBlockState', None),
    ('net.minecraft.world.entity.Entity', 'onGroundNoBlocks', None),
    ('net.minecraft.world.entity.Entity', 'finalMovementsThisTick', None),
    ('net.minecraft.world.entity.Entity', 'fluidOnEyes', None),
    ('net.minecraft.world.entity.Entity', 'updateFluidOnEyes', ''),
    ('net.minecraft.world.entity.Entity', 'updateInWaterStateAndDoWaterCurrentPushing', ''),
    ('net.minecraft.world.entity.LivingEntity', 'noJumpDelay', None),
    ('net.minecraft.world.entity.projectile.FireworkRocketEntity', 'attachedToEntity', None),
    ('net.minecraft.network.protocol.game.ClientboundEntityEventPacket', 'entityId', None),
    ('net.minecraft.network.protocol.game.ClientboundMoveEntityPacket', 'entityId', None),
    ('net.minecraft.network.protocol.game.ServerboundInteractPacket', 'entityId', None),
    ('net.minecraft.network.protocol.game.ServerboundMovePlayerPacket', 'onGround', None),
    ('net.minecraft.network.Connection', 'channel', None),
    ('net.minecraft.network.Connection', 'sentPackets', None),
    ('net.minecraft.network.Connection', 'packetListener', None),
    ('net.minecraft.network.Connection', 'address', None),
    ('net.minecraft.server.network.ServerCommonPacketListenerImpl', 'connection', None),
    ('net.minecraft.server.level.ChunkHolder', 'changedBlocksPerSection', None),
    ('net.minecraft.server.level.ChunkHolder', 'hasChangedSections', None),
    ('net.minecraft.server.level.ServerChunkCache', 'getVisibleChunkIfPresent', 'long'),
]
# only in some versions
OPTIONAL = {'finalMovementsThisTick', 'fluidOnEyes', 'updateFluidOnEyes', 'updateInWaterStateAndDoWaterCurrentPushing'}
# only in 26.x, which uses Mojang's names
NOT_HERE = {'fluidInteraction', 'trackerByFluid'}


def check_names():
    """Stops the build if Priv.java looks something up that isn't in BY_NAME: the plugin wouldn't run on Spigot 1.21.x."""
    text = open(os.path.join(ROOT, 'src/main/java/dev/wardenworks/anticheat/platform/Priv.java'), encoding='utf-8').read()
    used = set(re.findall(r'\b(?:var|field|method)\((?:[\w.]*\.)?(\w+)\.class, "(\w+)"', text))
    known = {(owner.split('.')[-1], member) for owner, member, _ in BY_NAME}
    missing = sorted(u for u in used - known if u[1] not in NOT_HERE)
    if not used or missing:
        sys.exit('not in BY_NAME: ' + ', '.join('.'.join(m) for m in missing))


def one(pattern):
    found = sorted(glob.glob(pattern))
    if not found:
        sys.exit('missing ' + pattern + ' (run BuildTools --remapped for that version)')
    return found[-1]


def read_mojang(path):
    """Mojang class -> (scrambled class, {field: scrambled}, {(method, params): scrambled})"""
    classes = {}
    cur = None
    for line in open(path, encoding='utf-8'):
        if line.startswith('#') or not line.strip():
            continue
        if not line.startswith(' '):
            m = re.match(r'(\S+) -> (\S+):', line)
            cur = [m.group(2), {}, {}]
            classes[m.group(1)] = cur
            continue
        m = re.match(r'\s+(?:\d+:\d+:)?(\S+) (\S+?)(?:\((.*)\))?(?::\d+:\d+)? -> (\S+)', line)
        if not m:
            continue
        _, name, params, obf = m.groups()
        if params is None and '(' not in line:
            cur[1][name] = obf
        else:
            cur[2][(name, params or '')] = obf
    return classes


def read_spigot_classes(path):
    out = {}
    for line in open(path, encoding='utf-8'):
        if line.startswith('#'):
            continue
        p = line.split()
        if len(p) == 2:
            out[p[0]] = p[1]
    return out


def names_file(mojang, spigot):
    lines = []
    for owner, member, params in BY_NAME:
        c = mojang.get(owner)
        if c is None:
            sys.exit('no class ' + owner)
        obf = c[1].get(member) if params is None else c[2].get((member, params))
        if obf is None:
            if member in OPTIONAL:
                continue
            sys.exit('no ' + owner + '.' + member)
        simple = re.split(r'[/$]', spigot.get(c[0], c[0]))[-1]
        lines.append(simple + '.' + member + '=' + obf)
    return '\n'.join(lines) + '\n'


def specialsource(ss, inheritance, src, dst, mappings, reverse):
    cmd = ['java', '-cp', ss + os.pathsep + inheritance, 'net.md_5.specialsource.SpecialSource', '--live', '-i', src, '-o', dst, '-m', mappings]
    if reverse:
        cmd.append('--reverse')
    r = subprocess.run(cmd, capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit('SpecialSource failed for ' + src + ':\n' + r.stdout + r.stderr)


def add_file(jar, name, text):
    with zipfile.ZipFile(jar, 'a') as z:
        z.writestr(name, text)


def main():
    check_names()
    ss = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(ROOT), 'ac-plugin-test', 'buildtools', 'BuildData', 'bin', 'SpecialSource.jar')
    if not os.path.isfile(ss):
        sys.exit('no SpecialSource jar at ' + ss)
    for kind, suffix in (('spigot', ''), ('spigot-selftest', '-selftest')):
        os.makedirs(os.path.join(ROOT, 'build', kind, 'impl'), exist_ok=True)
    for v, group in VERSIONS.items():
        server = os.path.dirname(one(M2 + '/minecraft-server/' + v + '-R*-SNAPSHOT/*-maps-mojang.txt'))
        mojang_map = one(server + '/*-maps-mojang.txt')
        spigot_map = one(server + '/*-maps-spigot.csrg')
        spigot_dir = os.path.dirname(one(M2 + '/spigot/' + v + '-R*-SNAPSHOT/*-remapped-mojang.jar'))
        remapped_mojang = one(spigot_dir + '/*-remapped-mojang.jar')
        remapped_obf = one(spigot_dir + '/*-remapped-obf.jar')
        names = names_file(read_mojang(mojang_map), read_spigot_classes(spigot_map))
        for kind, suffix in (('spigot', ''), ('spigot-selftest', '-selftest')):
            src = os.path.join(ROOT, 'versions', group, 'build', 'libs', 'impl-' + group + suffix + '.jar')
            if not os.path.isfile(src):
                sys.exit('missing ' + src + ' (build it first)')
            dst = os.path.join(ROOT, 'build', kind, 'impl', v + '-spigot.jar')
            with tempfile.TemporaryDirectory() as tmp:
                mid = os.path.join(tmp, 'obf.jar')
                specialsource(ss, remapped_mojang, src, mid, mojang_map, True)
                if os.path.exists(dst):
                    os.remove(dst)
                specialsource(ss, remapped_obf, mid, dst, spigot_map, False)
            add_file(dst, 'wardenworks-anticheat-names.properties', names)
        print(v, 'from', group, 'ok')


if __name__ == '__main__':
    main()
