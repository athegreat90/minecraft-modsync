#!/usr/bin/env python3
"""Disposable TLS three-host, independent migration and MariaDB restore drill.
Requires Docker daemon/build access, JDK keytool and openssl. Never targets a live stack.
"""
import argparse, hashlib, json, os, pathlib, re, secrets, shutil, ssl, subprocess, sys, time, urllib.request, uuid, zipfile
ROOT=pathlib.Path(__file__).resolve().parents[2]
WORK=ROOT/'.local/integration'
# The test images are thrown away, and Maven Central rate-limits shared CI addresses. Set MAVEN_MIRROR_URL empty to use Central only.
MAVEN_MIRROR=os.environ.get('MAVEN_MIRROR_URL','https://maven-central.storage-download.googleapis.com/maven2/')


def find_distribution_zip(src, component):
    """The versioned release zip of [component]; `modsync-client-*` must never match `modsync-client-tui-*`."""
    pattern = re.compile(rf'modsync-{component}-v?\d.*\.zip')
    return next((p for p in sorted(src.rglob('*.zip')) if pattern.fullmatch(p.name)), None)


def stage_prebuilt_contexts(prebuilt_dir):
    """Build minimal Docker contexts for server, agent and client from validated prebuilt outputs."""
    src = pathlib.Path(prebuilt_dir)
    contexts = WORK / 'contexts'
    contexts.mkdir(parents=True, exist_ok=True)
    server_jar = next(src.rglob('modsync-server.jar'), None)
    if server_jar is None:
        raise SystemExit(f'Missing modsync-server.jar in prebuilt directory: {src}')
    server_ctx = contexts / 'server'
    server_ctx.mkdir()
    shutil.copy2(server_jar, server_ctx / 'modsync-server.jar')
    shutil.copy2(ROOT / 'docker/server/Dockerfile', server_ctx / 'Dockerfile')
    shutil.copy2(ROOT / 'docker/server/Health.java', server_ctx / 'Health.java')
    shutil.copy2(ROOT / 'docker/server/entrypoint.sh', server_ctx / 'entrypoint.sh')
    (server_ctx / 'entrypoint.sh').chmod(0o755)
    result = {'server': {'context': str(server_ctx), 'dockerfile': 'Dockerfile', 'target': 'prebuilt'}}

    for component in ('agent', 'client'):
        ctx = contexts / component
        ctx.mkdir()
        dist_dest = ctx / 'distribution'
        install_dir = next((p for p in src.rglob(f'modsync-{component}') if p.is_dir() and (p / 'lib').is_dir()), None)
        if install_dir is not None:
            shutil.copytree(install_dir, dist_dest)
        else:
            zip_file = find_distribution_zip(src, component)
            if zip_file is None:
                raise SystemExit(f'Missing modsync-{component} distribution in prebuilt directory: {src}')
            with zipfile.ZipFile(zip_file) as zf:
                zf.extractall(ctx / '_unzipped')
            roots = [p for p in (ctx / '_unzipped').iterdir() if p.is_dir()]
            if len(roots) != 1:
                raise SystemExit(f'Unexpected archive layout in {zip_file}')
            shutil.move(str(roots[0]), str(dist_dest))
            shutil.rmtree(ctx / '_unzipped')
        bin_dir = dist_dest / 'bin'
        if bin_dir.is_dir():
            for script in bin_dir.iterdir():
                if script.is_file() and script.suffix != '.bat':
                    script.chmod(0o755)
        shutil.copy2(ROOT / 'docker/agent/Dockerfile', ctx / 'Dockerfile')
        shutil.copy2(ROOT / 'docker/agent/entrypoint.sh', ctx / 'entrypoint.sh')
        (ctx / 'entrypoint.sh').chmod(0o755)
        result[component] = {'context': str(ctx), 'dockerfile': 'Dockerfile', 'target': 'prebuilt', 'args': {'COMPONENT': component}}
    return result

def command(args, **kwargs):
    try:
        return subprocess.run(args,check=True,text=True,capture_output=True,**kwargs).stdout.strip()
    except subprocess.CalledProcessError as exc:
        # Arguments contain only fixture configuration/file paths, never real account credentials.
        for label, output in (("stdout",exc.stdout),("stderr",exc.stderr)):
            if output: print(f"Fixture command {label}:\n{output[-16000:]}",file=sys.stderr,flush=True)
        raise

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--prebuilt-dir',help='Directory containing validated modsync-server.jar and agent/client distributions')
    cli_args=parser.parse_args()
    command(['docker','info'])
    if WORK.exists(): raise SystemExit('Integration workspace already exists; inspect it before removing or rerunning')
    WORK.mkdir(parents=True)
    prebuilt=stage_prebuilt_contexts(cli_args.prebuilt_dir) if cli_args.prebuilt_dir else None
    fixtures=WORK/'fixtures'; pki=WORK/'pki'; fixtures.mkdir(); pki.mkdir(); (fixtures/'artifacts').mkdir(); (fixtures/'secrets').mkdir()
    for name in ['agent','agent2','client','client2','instance','instance2']:
        (WORK/name).mkdir(); (WORK/name).chmod(0o777)
    mods=fixtures/'minecraft/server/mods'; mods.mkdir(parents=True)
    artifacts=[]
    for project,kind in [('required','BOTH_REQUIRED'),('server','SERVER_ONLY'),('personal','CLIENT_ONLY'),('extra','CLIENT_REQUIRED')]:
        path=fixtures/'artifacts'/f'{project}.jar'
        with zipfile.ZipFile(path,'w') as jar:
            entry=zipfile.ZipInfo('META-INF/neoforge.mods.toml',(2020,1,1,0,0,0))
            jar.writestr(entry,f'modLoader="javafml"\nloaderVersion="[1,)"\nlicense="MIT"\n[[mods]]\nmodId="{project}"\nversion="1"')
        artifacts.append({'projectId':project,'versionId':project+'-v1','fileName':path.name,'sha512':hashlib.sha512(path.read_bytes()).hexdigest(),'size':path.stat().st_size,'url':'https://cdn.modrinth.com/data/'+path.name,'minecraftVersions':['1.21.1'],'loaders':['neoforge'],'classification':kind,'dependencies':[],'evidence':[]})
        if project not in ('personal','extra'): shutil.copy(path,mods/path.name)
    (fixtures/'artifacts.json').write_text(json.dumps(artifacts))
    for name in ['db_password','db_root_password','bootstrap_password','user_password']:
        (fixtures/'secrets'/name).write_text(secrets.token_hex(24))
    command(['openssl','req','-x509','-newkey','rsa:2048','-nodes','-keyout',str(pki/'key.pem'),'-out',str(pki/'cert.pem'),'-days','2','-subj','/CN=modsync.test','-addext','subjectAltName=DNS:modsync.test,DNS:api.modrinth.com,DNS:cdn.modrinth.com,DNS:localhost,IP:127.0.0.1'])
    command(['openssl','pkcs12','-export','-in',str(pki/'cert.pem'),'-inkey',str(pki/'key.pem'),'-out',str(pki/'server.p12'),'-passout','pass:fixture-only'])
    command(['keytool','-importcert','-noprompt','-alias','fixture','-file',str(pki/'cert.pem'),'-keystore',str(pki/'trust.p12'),'-storetype','PKCS12','-storepass','fixture-only'])
    # Disposable fixture keys must be readable by the non-root test containers.
    for f in pki.iterdir(): f.chmod(0o644)
    trust='-Djavax.net.ssl.trustStore=/pki/trust.p12 -Djavax.net.ssl.trustStorePassword=fixture-only'
    mounts=[f'{fixtures}:/fixtures:ro',f'{pki}:/pki:ro']
    services={}
    for db in ['mariadb','mariadb2']:
        services[db]={'image':'mariadb:11.4.14','environment':{'MARIADB_DATABASE':'modsync','MARIADB_USER':'modsync','MARIADB_PASSWORD_FILE':'/run/secrets/db_password','MARIADB_ROOT_PASSWORD_FILE':'/run/secrets/db_root_password'},'volumes':[f'{fixtures}/secrets:/run/secrets:ro',f'{db}:/var/lib/mysql'],'networks':['database'],'healthcheck':{'test':['CMD','healthcheck.sh','--connect','--innodb_initialized'],'interval':'2s','timeout':'3s','retries':60}}
    for name,db in [('backend','mariadb'),('backend2','mariadb2')]:
        server_build=prebuilt['server'] if prebuilt else {'context':str(ROOT),'dockerfile':'docker/server/Dockerfile','args':{'MAVEN_MIRROR_URL':MAVEN_MIRROR}}
        services[name]={'image':'modsync-integration-server:local','build':server_build,'environment':{'MODSYNC_DB_URL':f'jdbc:mariadb://{db}:3306/modsync','MODSYNC_DB_PASSWORD_FILE':'/fixtures/secrets/db_password','MODSYNC_BOOTSTRAP_PASSWORD_FILE':'/fixtures/secrets/bootstrap_password','SERVER_PORT':'8443','SERVER_SSL_KEY_STORE':'file:/pki/server.p12','SERVER_SSL_KEY_STORE_PASSWORD':'fixture-only','MODSYNC_HEALTH_URL':'https://localhost:8443/actuator/health','JAVA_TOOL_OPTIONS':trust},'volumes':mounts,'ports':['127.0.0.1::8443'],'networks':{'a':{'aliases':['modsync.test']},'c':{'aliases':['modsync.test']},'metadata':{} ,'database':{},'ingress':{}},'depends_on':{db:{'condition':'service_healthy'}}}
    services['modrinth']={'image':'python:3.13.7-alpine3.22','command':['python','/test/fake_modrinth.py'],'volumes':mounts+[f'{ROOT}/scripts/integration:/test:ro'],'networks':{'metadata':{'aliases':['api.modrinth.com']},'c':{'aliases':['cdn.modrinth.com']}}}
    for service,component,network,instance in [('agent','agent','a',None),('agent2','agent','a',None),('client','client','c','instance'),('client2','client','c','instance2')]:
        volumes=mounts+[f'{WORK/service}:/app/state']
        if component=='agent': volumes+=[f'{fixtures}/minecraft:/minecraft:ro']
        else: volumes+=[f'{WORK/instance}:/minecraft-instance']
        comp_build=prebuilt[component] if prebuilt else {'context':str(ROOT),'dockerfile':'docker/agent/Dockerfile','args':{'COMPONENT':component,'MAVEN_MIRROR_URL':MAVEN_MIRROR}}
        services[service]={'image':f'modsync-integration-{component}:local','build':comp_build,'environment':{'JAVA_TOOL_OPTIONS':trust},'volumes':volumes,'networks':[network],'profiles':['tools']}
    compose=WORK/'compose.json'; compose.write_text(json.dumps({'name':'modsync-integration','services':services,'networks':{**{n:{'internal':True} for n in ['a','c','metadata','database']},'ingress':{}},'volumes':{'mariadb':{},'mariadb2':{}}},indent=2))
    base=['docker','compose','-f',str(compose)]
    def dc(*args): return command(base+list(args))
    def cli(service,*args): return dc('run','--rm','--no-deps',service,*args)
    results={}
    endpoint=''
    context=ssl.create_default_context(cafile=str(pki/'cert.pem'))
    admin_token=None
    def api(path,method='GET',body=None,token=None):
        data=None if body is None else json.dumps(body).encode()
        req=urllib.request.Request(endpoint+'/api/v1/'+path,data=data,method=method,headers={'Content-Type':'application/json','X-ModSync-Protocol':'1','X-ModSync-Version':'0.2.0',**({'Authorization':'Bearer '+token} if token else {})})
        with urllib.request.urlopen(req,context=context,timeout=30) as response:
            payload = response.read()
            try:
                return json.loads(payload)
            except json.JSONDecodeError as error:
                raise RuntimeError(f'Fixture API {method} {path}: status={response.status}, bytes={len(payload)}, correlation={response.headers.get("X-Correlation-ID")}') from error
    def admin(path,method='GET',body=None): return api(path,method,body,admin_token)
    def wait(service):
        nonlocal endpoint
        for attempt in range(15):
            try:
                port=dc('port',service,'8443').rsplit(':',1)[1]
                break
            except subprocess.CalledProcessError:
                if attempt == 14:
                    print(dc('logs','--no-color','--tail','120',service),file=sys.stderr,flush=True)
                    raise
                time.sleep(1)
        endpoint='https://127.0.0.1:'+port
        for _ in range(90):
            try: return api('info')
            except Exception: time.sleep(2)
        print(dc('logs','--no-color','--tail','120',service),file=sys.stderr,flush=True)
        raise RuntimeError('TLS backend readiness timeout')
    def enroll(service,plane):
        enrollment=admin('admin/enrollments','POST',{'ttlSeconds':600})
        (fixtures/'enrollment-token').write_text(enrollment['token'])
        cli(service,'setup','--server-url','https://modsync.test:8443','--trust-server-id',plane)
        result=cli(service,'register','--enrollment-token-file','/fixtures/enrollment-token')
        agent=result.split('Agent enrolled: ')[-1].strip()
        uuid.UUID(agent); cli(service,'map','primary','/minecraft/server/mods'); return agent
    def client_setup(service,plane):
        cli(service,'setup','--server-url','https://modsync.test:8443','--trust-server-id',plane)
        cli(service,'login','--username','player','--password-file','/fixtures/secrets/user_password')
        cli(service,'instances','add','game','/minecraft-instance','--minecraft-version','1.21.1','--loader','neoforge')
    try:
        dc('up','-d','--build','backend','modrinth'); plane=wait('backend')['controlPlaneId']
        dc('build','agent','client')
        admin_token=api('auth/login','POST',{'username':'admin','password':(fixtures/'secrets/bootstrap_password').read_text(),'deviceId':str(uuid.uuid4())})['token']
        server=admin('admin/servers','POST',{'name':'Fixture server','minecraftVersion':'1.21.1','loader':'neoforge'})
        agent=enroll('agent',plane); admin(f'admin/servers/{server}/assignment','PUT',{'agentId':agent,'mapping':'primary'}); cli('agent','scan','--server',server)
        inventory=admin(f'admin/servers/{server}/inventory')
        for artifact in artifacts[:2]: admin(f'admin/servers/{server}/classification','PUT',{'sha512':artifact['sha512'],'classification':artifact['classification'],'reason':'Deterministic fixture approval'})
        manifest=admin(f'admin/servers/{server}/publish','POST',{'scanId':inventory['scan']['scanId'],'artifacts':artifacts[:2]})
        admin('admin/users','POST',{'username':'player','password':(fixtures/'secrets/user_password').read_text()})
        player=api('auth/login','POST',{'username':'player','password':(fixtures/'secrets/user_password').read_text(),'deviceId':str(uuid.uuid4())})['token']
        empty_profile=str(uuid.uuid4())
        api('personal/'+empty_profile,'PUT',{'id':empty_profile,'name':'Empty profile transport check','artifacts':[]},player)
        profile=str(uuid.uuid4()); api('personal/'+profile,'PUT',{'id':profile,'name':'Portable preferences','artifacts':[artifacts[2]]},player)
        client_setup('client',plane)
        def sync(service):
            cli(service,'sync','plan','--instance','game','--server',server,'--profile',profile,'--out','/app/state/plan.json')
            cli(service,'sync','apply','--instance','game','--plan','/app/state/plan.json')
            cli(service,'sync','verify','--instance','game')
        sync('client'); sync('client'); results['three_host_and_idempotence']='passed'
        assert (WORK/'instance/mods/required.jar').read_bytes()==(fixtures/'artifacts/required.jar').read_bytes()
        assert not (WORK/'instance/mods/server.jar').exists()
        results['required_server_only_personal_hashes']='passed'
        client_setup('client2',plane); sync('client2'); results['client_migration']='passed'
        replacement=enroll('agent2',plane); admin(f'admin/servers/{server}/assignment','PUT',{'agentId':replacement,'mapping':'primary'})
        try: cli('agent','scan','--server',server); raise AssertionError('Old agent still owns server')
        except subprocess.CalledProcessError: pass
        cli('agent2','scan','--server',server)
        assert admin(f'servers/{server}/manifest')==manifest; assert len(admin('servers'))==1
        results['agent_migration_and_duplicate_ownership']='passed'
        # A failed delivery during a real backend outage must leave accepted state intact.
        dc('stop','backend')
        try: cli('agent2','scan'); raise AssertionError('Disconnected agent reported success')
        except subprocess.CalledProcessError: pass
        dc('start','backend'); wait('backend'); cli('agent2','scan'); assert admin(f'servers/{server}/manifest')==manifest
        results['network_interruption_and_reconnection']='passed'
        # Consistent backup with application writers stopped; restore to a separate MariaDB host.
        dc('stop','backend')
        backup=WORK/'backup.sql'
        command(['sh',str(ROOT/'scripts/backup/export.sh'),str(compose),str(backup)])
        dc('up','-d','--wait','mariadb2')
        command(['sh',str(ROOT/'scripts/backup/import.sh'),str(compose),str(backup)],env={**os.environ,'MODSYNC_DATABASE_SERVICE':'mariadb2','MODSYNC_RESTORE_CONFIRMED':'fresh-database'})
        dc('up','-d','backend2'); assert wait('backend2')['controlPlaneId']==plane
        assert admin(f'servers/{server}/manifest')==manifest
        cli('agent2','scan'); cli('client','connection','test'); cli('client2','connection','test'); sync('client2')
        results['backend_migration_dns_change_and_mariadb_restore']='passed'
        cli('client2','sync','rollback','--instance','game'); results['rollback']='passed'
        # Host A gains an approved client-required mod: it is published automatically, installed by the eligible
        # Host C client into the registered instance, and Host B reports the resulting coverage.
        admin(f'admin/servers/{server}/classification','PUT',{'sha512':artifacts[3]['sha512'],'classification':'CLIENT_REQUIRED','reason':'Deterministic fixture approval'})
        admin(f'admin/servers/{server}/publication-policy','PUT',{'policy':'REVIEW_UNKNOWN'})
        shutil.copy(fixtures/'artifacts/extra.jar',mods/'extra.jar')
        cli('agent2','scan')
        for _ in range(30):
            if any(entry['outcome']=='PUBLISHED' for entry in admin(f'admin/servers/{server}/publications')): break
            time.sleep(2)
        else: raise AssertionError('Automatic publication did not complete')
        latest=admin(f'servers/{server}/manifest')
        assert latest['revision']==manifest['revision']+1 and any(a['fileName']=='extra.jar' for a in latest['artifacts'])
        cli('client','auto','enable','--instance','game','--server',server,'--profile',profile,'--yes')
        cli('client','auto','run','--once')
        assert (WORK/'instance/mods/extra.jar').read_bytes()==(fixtures/'artifacts/extra.jar').read_bytes()
        assert (WORK/'instance/mods/required.jar').exists() and (WORK/'instance/mods/personal.jar').exists()
        assert not (WORK/'instance/mods/server.jar').exists()
        coverage=admin(f'admin/servers/{server}/coverage')
        assert coverage['manifestRevision']==latest['revision']
        assert any(row['instanceName']=='game' and row['status']=='UP_TO_DATE' for row in coverage['rows']),coverage
        results['automatic_publication_installation_and_coverage']='passed'
    except Exception:
        print(dc('logs','--no-color','--tail','120','backend','backend2'),file=sys.stderr,flush=True)
        raise
    finally:
        (WORK/'results.json').write_text(json.dumps(results,indent=2)+'\n')
        if os.environ.get('MODSYNC_KEEP_FIXTURES')!='true': dc('down','--volumes','--remove-orphans')
    print(json.dumps(results,indent=2))
if __name__=='__main__': main()
