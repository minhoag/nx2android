import hashlib, json, re
from pathlib import Path

from porter.upstream import BuildError, settings_registry

_HEX64 = re.compile(r'[0-9a-f]{64}')


def runtime_profile_env(rows):
    """Profile-scoped runtime env defaults (excluding Python translator/build tools such as shader_vk.py),
    bundled in the APK so legacy env.txt files still receive required profile runtime gates."""
    reg = settings_registry.load()
    out = []
    for row in rows or ():
        k, eq, v = row.partition('=')
        if not eq or not k: continue
        s = reg.get(k)
        if not s or s.scope != 'profile': continue
        if all(tok.endswith('.py') for tok in s.where.split()): continue
        out.append(f'{k}={v}')
    return out


def load_migrations(profile_dir, package, title_id, version, expected_data_identity):
    """Load narrow authorized predecessor tuples from <profile_dir>/runtime_migrations.json whose
    package, title_id, version and canonical data_identity exactly match this build."""
    path = Path(profile_dir) / 'runtime_migrations.json'
    if not path.is_file(): return []
    try:
        raw = json.loads(path.read_text(encoding='utf-8'))
    except (OSError, ValueError) as e:
        raise BuildError(f'{path}: invalid runtime migrations file: {e}') from e
    if not isinstance(raw, list):
        raise BuildError(f'{path}: runtime_migrations.json must be a JSON list')
    matched = []
    seen = set()
    for idx, entry in enumerate(raw):
        if not isinstance(entry, dict):
            raise BuildError(f'{path}[{idx}]: entry must be a JSON object')
        if (entry.get('package') != package
                or entry.get('title_id') != title_id
                or entry.get('version') != version):
            continue
        profile_h = entry.get('profile_h')
        if not isinstance(profile_h, str) or not _HEX64.fullmatch(profile_h):
            raise BuildError(f'{path}[{idx}]: invalid profile_h')
        rb = entry.get('runtime_bundle')
        if rb is not None and (not isinstance(rb, str) or not _HEX64.fullmatch(rb)):
            raise BuildError(f'{path}[{idx}]: invalid runtime_bundle')
        ident = entry.get('data_identity')
        if not isinstance(ident, dict) or 'romfs' not in ident or 'romfs_overrides' not in ident:
            raise BuildError(f'{path}[{idx}]: missing data_identity')
        if ident != expected_data_identity:
            continue
        key = (profile_h, rb)
        if key not in seen:
            seen.add(key)
            matched.append({'profile_h': profile_h, 'runtime_bundle': rb})
    return matched


def build(directory, patched, shaders, font_files, fps_files, package, title_id, version, profile_h, data_identity=None, migrations=None, profile_env=()):
    patched = Path(patched)
    if not profile_h: raise BuildError('runtime bundle needs the built host profile hash; port the game again')
    sources = {}
    modules = sorted(patched.glob('*.patched.bin'))
    if not modules: raise BuildError(f'{patched}: no rewritten modules for the runtime bundle')
    for binary in modules:
        name = binary.name[:-len('.patched.bin')]
        if not re.fullmatch(r'[A-Za-z0-9_-]+', name): raise BuildError(f'{binary}: invalid module name')
        for suffix in ('.patched.bin', '.fixups.tsv', '.gates.tsv'):
            source = patched / (name + suffix)
            if not source.is_file(): raise BuildError(f'{source}: missing runtime module file')
            sources['mods/' + source.name] = source
        source = patched / (name + '.compat.tsv')
        if source.is_file(): sources['mods/' + source.name] = source
    compat = patched / 'compat.tsv'
    if compat.is_file(): sources['mods/compat.tsv'] = compat
    nro = patched / 'nro.tsv'
    if nro.is_file():
        sources['mods/nro.tsv'] = nro
        for line in nro.read_text(encoding='utf-8').splitlines():
            if not line.strip() or line.startswith('#'): continue
            fields = line.split()
            if len(fields) != 3: raise BuildError(f'{nro}: invalid NRO row')
            if fields[0] != 'refused' and f'mods/{fields[0]}.patched.bin' not in sources:
                raise BuildError(f'{nro}: missing rewritten NRO {fields[0]}')
    if shaders: sources['shaders.dmsv'] = Path(shaders)
    sources.update(font_files)
    sources.update(fps_files)
    cleanup = {}
    for binary in modules:
        name = binary.name[:-len('.patched.bin')]
        for suffix in ('.cuts.tsv', '.obs.tsv', '.sites.tsv'):
            p = patched / (name + suffix)
            if p.is_file(): cleanup['mods/' + p.name] = p
    provenance = patched / 'build_src.sha256'
    if provenance.is_file(): cleanup['mods/build_src.sha256'] = provenance

    def records(files):
        result = []
        for name, source in sorted(files.items()):
            digest = hashlib.sha256()
            with source.open('rb') as f:
                for chunk in iter(lambda: f.read(1024 * 1024), b''): digest.update(chunk)
            result.append(dict(path=name, size=source.stat().st_size, sha256=digest.hexdigest()))
        return result

    env_defaults = runtime_profile_env(profile_env)
    manifest = dict(format=1, package=package, title_id=title_id, version=version, profile_h=profile_h,
                    files=records(sources), cleanup=records(cleanup))
    if data_identity is not None: manifest['data_identity'] = data_identity
    if migrations: manifest['migrations'] = list(migrations)
    if env_defaults: manifest['profile_env'] = env_defaults
    encoded = json.dumps(manifest, sort_keys=True, separators=(',', ':'), ensure_ascii=True).encode('utf-8')
    directory = Path(directory); directory.mkdir(parents=True, exist_ok=True)
    path = directory / 'manifest.json'; path.write_bytes(encoded)
    flags = [a for name, source in sorted(sources.items()) for a in ('--asset', f'runtime/{name}={source}')]
    if env_defaults:
        env_path = directory / 'profile_env.txt'
        env_path.write_text('\n'.join(env_defaults) + '\n', encoding='utf-8', newline='\n')
        flags += ['--asset', f'runtime/profile_env.txt={env_path}']
    flags += ['--asset', f'runtime/manifest.json={path}']
    return manifest, hashlib.sha256(encoded).hexdigest(), flags
