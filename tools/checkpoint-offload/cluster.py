# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

import hashlib
import os
import re
import secrets
import shutil
import subprocess
import sys
import time
from pathlib import Path
import pymysql
from pymysql.cursors import DictCursor
root=Path.cwd()
mode=sys.argv[3]
cp=os.environ['CHECKPOINT_CP']
run=Path(sys.argv[1]).resolve()
L,O=run/'leader',run/'observer'
assert not run.exists()
pwd=secrets.token_hex(12)
sha=lambda x: hashlib.sha1(x).digest()
password='*'+sha(sha(pwd.encode())).hex().upper()
procs={}
def start(d,restart=False):
    offset=0 if d==L else (100 if d==O else 200)
    if not restart:
        for sub in ['log','conf','doris-meta/image','tasks']: (d/sub).mkdir(parents=True,exist_ok=True)
        (d/'conf/fe.conf').write_text(f"""priority_networks = 127.0.0.1/32
heartbeat_interval_second = 1
http_port = {18030+offset}
rpc_port = {19020+offset}
query_port = {19030+offset}
edit_log_port = {19010+offset}
arrow_flight_sql_port = -1
enable_checkpoint = false
enable_checkpoint_offload = {str(mode!='stock').lower()}
checkpoint_offload_max_entries = {100 if mode=='step' else 0}
checkpoint_offload_min_free_mb = {999999 if mode=='pressure' and d==O else 100}
checkpoint_offload_timeout_seconds = 15
checkpoint_offload_stop_heap_percent = {1 if mode=='early' else 55}
check_java_version = false
initial_root_password = {password}
edit_log_roll_num = 1000000
sys_log_level = INFO
""")

    opts=re.findall(r'--add-opens=[^ "\n]+',(root/'conf/fe.conf').read_text())
    cmd=['java','-Xms512m','-Xmx2048m','-XX:ActiveProcessorCount=4','-Xlog:gc:file=gc.log',*opts,
         '-cp',cp,'CheckpointProbe']
    if d==L and mode!='election':
        cmd.insert(1, '-Dtest.routeHeartbeat=true')
    if d!=L: cmd+=['-helper','127.0.0.1:19010']
    p=subprocess.Popen(cmd,cwd=d,env=dict(os.environ,DORIS_HOME=str(d),PID_DIR=str(d),LOG_DIR=str(d/'log')),stdout=open(d/'console','a'),stderr=subprocess.STDOUT)
    procs[d]=p
    print(d,p.pid,flush=True)
    for _ in range(240):
        if p.poll()!=None: raise RuntimeError((d,p.returncode))
        try:
            c=pymysql.connect(host='127.0.0.1',port=19030+offset,user='root',password=pwd,cursorclass=DictCursor,read_timeout=10,autocommit=True)
            (d/'monitor').touch()
            return c.cursor()
        except Exception as e:
            if _%40==39: print(e,flush=True)
            time.sleep(.25)
    raise TimeoutError(d)
def sql(c,q):
    c.execute(q)
    return list(c.fetchall())
def stop(d):
    p=procs[d]
    if p.poll()==None:
        p.terminate()
        try: p.wait(15)
        except subprocess.TimeoutExpired: p.kill(); p.wait()
def election():
    a=start(L)
    followers=[O,run/'second']
    for index,d in enumerate(followers,1):
        port=19010+index*100
        sql(a,f'ALTER SYSTEM ADD FOLLOWER "127.0.0.1:{port}"')
        name=next(x['Name'] for x in sql(a,'show frontends') if int(x['EditLogPort'])==port)
        image=d/'doris-meta/image'
        image.mkdir(parents=True)
        shutil.copy(L/'doris-meta/image/VERSION',image)
        (image/'ROLE').write_text(f'role=FOLLOWER\nname={name}\n')
        start(d)
    sql(a,'create database elected')
    time.sleep(2)
    before={d:(d/'worker').read_text() for d in followers}
    procs[L].kill()
    procs[L].wait()
    for _ in range(450):
        time.sleep(.1)
        for d in followers:
            if (d/'master').exists():
                worker,epoch=(d/'master').read_text().split(',')
                assert before[d]==worker and int(epoch)>1
                print('promoted',d.name,'worker',worker,'epoch',epoch,flush=True)
                (d/'roll').touch()
                time.sleep(.3)
                (d/'baseline').touch()
                for _ in range(150):
                    time.sleep(.1)
                    if 'Published checkpoint' in (d/'log/fe.log').read_text():
                        print('published after promotion')
                        return
                raise TimeoutError('publication after election')
    raise TimeoutError('no election')

def experiment(n):
    a=start(L)
    role='FOLLOWER' if mode=='follower' else 'OBSERVER'
    sql(a,f'ALTER SYSTEM ADD {role} "127.0.0.1:19110"')
    fes=sql(a,'show frontends')
    name=next(x['Name'] for x in fes if int(x['EditLogPort'])==19110)
    image=O/'doris-meta/image'
    image.mkdir(parents=True)
    shutil.copy(L/'doris-meta/image/VERSION',image)
    (image/'ROLE').write_text(f'role={role}\nname={name}\n')
    b=start(O)
    print('cluster joined',flush=True)
    sql(a,'create database ckdb')
    for i in range(n):
        if mode=='step' and i==50:
            (L/'roll').touch()
            for _ in range(100):
                time.sleep(.05)
                if (L/'target').exists(): break
            first_roll=int((L/'target').read_text())
            (L/'target').unlink()
        sql(a,f'create view ckdb.v{i} as select {i} as k, "value{i}" as v')
    (L/'roll').touch()
    for _ in range(300):
        time.sleep(.05)
        if (L/'target').exists() and len(sql(b,'show tables from ckdb'))==n: break
    target=int((L/'target').read_text())
    for _ in range(120):
        if mode=='stock': break
        sample=L/f'heartbeat-{target}'
        if sample.exists() and sample.read_text().startswith(name+','):
            assert sample.read_text().split(',')[-1] == ('false' if mode=='pressure' else 'true')
            print('Thrift heartbeat confirmed',sample.read_text(),flush=True)
            break
        time.sleep(.1)
    else: raise TimeoutError("observer heartbeat")
    for d in (L,O): (d/'gc').touch()
    time.sleep(.6)
    start_ms=int(time.time()*1000)
    (L/'baseline').touch()
    dest=L/f'doris-meta/image/image.{target}'
    peer=O/f'doris-meta/image/image.{target}'
    if mode=='pressure':
        for _ in range(150):
            time.sleep(.1)
            if 'peer rejected checkpoint' in (L/'log/fe.log').read_text(): break
        else: raise AssertionError("no failed push")
        assert dest.exists() and not peer.exists()
        assert f'Failed checkpoint {target} on {name}' not in (L/'log/fe.log').read_text()
        assert "Distributed checkpoint" not in (L/'log/fe.log').read_text()
        (O/'recover').touch()
    for _ in range(800):
        time.sleep(.05)
        log=(L/'log/fe.log').read_text()
        if (f'checkpoint finished save image.{target}' if mode=='stock' else f'Distributed checkpoint {target},') in log:
            break
    else: raise TimeoutError(target)
    end_ms=int(time.time()*1000)
    assert dest.exists()
    if mode!='stock':
        assert dest.read_bytes()==peer.read_bytes()
        assert f'from {name} epoch' in log if mode!='pressure' else f'from {name} epoch' not in log
    if mode=='early': assert "Distributed checkpoint 1024," in log
    if mode=='step':
        assert "Distributed checkpoint 100," in log
        assert "delete database name 1\n" in log and first_roll<100
        print("deleted sealed BDB segment through",first_roll)
    print('target',target,'bytes',dest.stat().st_size,'elapsed',end_ms-start_ms)
    for d in (L,O):
        rows=[list(map(int,line.split(','))) for line in (d/'samples.csv').read_text().splitlines()]
        rows=[r for r in rows if start_ms<=r[0]<=end_ms]
        print(d.name,'peak_delta_MiB',round((max(r[1] for r in rows)-rows[0][1])/2**20,2),
              'cpu_ms',round((rows[-1][2]-rows[0][2])/1e6,2))
    assert len(sql(b,'show tables from ckdb'))==n
    if mode=='follower':
        print('follower distributed')
        return
    stop(O)
    stop(L)
    (L/"monitor").unlink()
    a=start(L,True)
    assert len(sql(a,'show tables from ckdb'))==n
    print('restart passed',flush=True)
try:
    if mode=='election': election()
    else: experiment(int(sys.argv[2]))
finally:
    for d in list(procs): stop(d)
