import {execSync} from 'child_process'; import fs from 'fs';
const sh=(c,o={})=>{try{return execSync(c,{encoding:'utf8',maxBuffer:1e8,stdio:['ignore','pipe','pipe'],...o})}catch(e){return 'ERR '+(e.stderr||e.message)}};
const adb=c=>sh('adb '+c), zz=ms=>new Promise(r=>setTimeout(r,ms)), log=(...a)=>console.log(...a.map(x=>typeof x==='string'?x:JSON.stringify(x)));
let shots=0;const pos={}; const shot=n=>sh(`adb exec-out screencap -p > hasil/${String(++shots).padStart(2,'0')}-${n}.png`);
async function tap(text,wait=1200){for(let i=0;i<6;i++){adb('shell rm -f /sdcard/u.xml');adb('shell uiautomator dump /sdcard/u.xml');const x=adb('shell cat /sdcard/u.xml');
 for(const m of x.matchAll(/text="([^"]+)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/g))pos[m[1]]=[(+m[2]+ +m[4])>>1,(+m[3]+ +m[5])>>1];
  const m=[...x.matchAll(/<node [^>]*>/g)].map(m=>m[0]).find(n=>n.includes(`text="${text}"`)||(text.endsWith('*')&&n.includes(`text="${text.slice(0,-1)}`)));
  if(m){const b=m.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/).slice(1).map(Number);adb(`shell input tap ${(b[0]+b[2])>>1} ${(b[1]+b[3])>>1}`);await zz(wait);return true;}if(!x.includes('<node')&&pos[text]){adb(`shell input tap ${pos[text].join(' ')}`);await zz(wait);return true;}await zz(700);}
  log('TIDAK KETEMU',text,[...adb('shell cat /sdcard/u.xml').matchAll(/text="([^"]+)"/g)].map(m=>m[1]));shot('gagal');return false;}
log(adb('install -r app/build/outputs/apk/debug/app-debug.apk'));
for(const p of ['CAMERA','RECORD_AUDIO','POST_NOTIFICATIONS'])adb(`shell pm grant id.liveswitcher android.permission.${p}`);
adb('shell appops set id.liveswitcher PROJECT_MEDIA allow');adb('logcat -G 8M');adb('logcat -c');
adb('shell am start -n id.liveswitcher/.MainActivity');await zz(5000);shot('awal');await tap('Server',6000);shot('server');
const pin=(adb('shell run-as id.liveswitcher cat shared_prefs/app.xml').match(/name="pin">(\d+)/)||[])[1];log('pin',!!pin);
adb('forward tcp:18080 tcp:8080');
let st={},h264=[],n={1:0,2:0,3:0},lastJ=null,sizes=[],keys=0,peak=0;
function ws(role){const w=new WebSocket('ws://127.0.0.1:18080/ws');w.binaryType='arraybuffer';w.onopen=()=>{w.send(`hello ${role} ${pin}`);if(role==='viewer')w.send('audio 1')};w.onclose=()=>{if(!over&&role==='control')setTimeout(()=>c=ws('control'),300)};
 w.onmessage=e=>{if(typeof e.data==='string'){if(role==='control'&&e.data[0]==='{'){const j=JSON.parse(e.data);if(!j.levels)st=j;}return;}if(role!=='viewer')return;const b=Buffer.from(e.data);n[b[0]]++;if(b[0]===1)lastJ=b;if(b[0]===3){h264.push(b);if(b[3])keys++;}};return w;}
let over=false,c=ws('control');await zz(500);const v=ws('viewer');await zz(1500);
const dump=name=>{while(h264.length&&!h264[0][3])h264.shift();if(!h264.length)return log(name,'tanpa h264');fs.writeFileSync('/tmp/x.h264',Buffer.concat(h264.map(b=>b.subarray(8))));const ts=h264.map(b=>b.readUInt32BE(4));
 log(name,'frame',h264.length,'key',keys,'rot',h264.at(-1)[2],'durasi ms',ts.at(-1)-ts[0],'byte',h264.reduce((s,b)=>s+b.length,0),sh('ffprobe -v error -count_frames -show_entries stream=profile,width,height,has_b_frames,nb_read_frames -of csv=p=0 /tmp/x.h264').trim());
 log(sh(`ffmpeg -v error -y -sseof -1 -i /tmp/x.h264 -update 1 -q:v 4 hasil/${name}.jpg 2>&1 || ffmpeg -v error -y -i /tmp/x.h264 -update 1 -q:v 4 hasil/${name}.jpg`));};
const reset=()=>{h264=[];keys=0;n={1:0,2:0,3:0};};
const home=async()=>{adb('shell input keyevent 3');await zz(1500)},app=async()=>{adb('shell am start -n id.liveswitcher/.MainActivity');await zz(2000)};
const move=async s=>{for(let i=0;i<s;i++){adb('shell input swipe 540 1900 540 500 200');await zz(250);adb('shell input keyevent 3');await zz(250);}};


const {spawn}=await import('child_process');fs.mkdirSync('/tmp/m',{recursive:true});
sh('ffmpeg -v error -y -f lavfi -i testsrc2=s=1920x1080:r=30:d=12 -f lavfi -i "sine=600:r=48000:d=12" -c:v libx264 -profile:v high -pix_fmt yuv420p -preset veryfast -c:a aac -ac 2 -shortest /tmp/m/v.mp4');
const post=async(f,name)=>{const r=await fetch('http://127.0.0.1:18080/media',{method:'POST',headers:{'X-Pin':pin,'X-Name':encodeURIComponent(name)},body:fs.readFileSync(f)});log('unggah',name,r.status,await r.text());};
await post('/tmp/m/v.mp4','Uji video.mp4');sh('ffmpeg -v error -y -f lavfi -i color=green:s=800x600 -frames:v 1 /tmp/m/g.jpg');await post('/tmp/m/g.jpg','hijau.jpg');await zz(500);log('files',st.files);
let audio=[],net={},med;const om=v.onmessage;v.onmessage=e=>{if(typeof e.data!=='string'){const b=Buffer.from(e.data);if(b[0]===2)audio.push(b.subarray(4));}om(e);};
const oc=c.onmessage;c.onmessage=e=>{if(typeof e.data==='string'&&e.data.startsWith('{"levels'))med=JSON.parse(e.data);oc(e);};
const id=n=>encodeURIComponent(st.files.find(f=>f.name===n).id);
const zc=()=>{const x=new Int16Array(Buffer.concat(audio).buffer.slice(0));const b=Buffer.concat(audio);let z=0,p=0,n=b.length/2;for(let i=1;i<n;i++){const a=b.readInt16LE(i*2-2),q=b.readInt16LE(i*2);if(a<0&&q>=0)z++;p=Math.max(p,Math.abs(q));}return {detik:+(n/44100).toFixed(1),hz:Math.round(z/(n/44100)),puncak:p};};
c.send('media play '+id('Uji video.mp4'));await zz(2500);c.send('slot 0 200');reset();audio=[];await zz(5000);log('galeri jpeg',n,zc(),med.media,st.sources.find(s=>s.id===200));if(lastJ)fs.writeFileSync('hasil/galeri.jpg',lastJ.subarray(4));
c.send('media pause');await zz(800);reset();audio=[];await zz(1500);log('jeda',n,med.media);c.send('codec h264');c.send('media resume');await zz(1500);reset();await zz(4500);dump('galeri-h264');log(med.media,n);await zz(4000);log('akhir',med.media);
c.send('media loop 1');c.send('media play '+id('Uji video.mp4'));await zz(15500);log('ulang',med.media);
// siaran + rekam bersamaan
const srv=spawn('ffmpeg',['-v','error','-y','-listen','1','-i','rtmp://0.0.0.0:1935/live/kunci','-c','copy','/tmp/m/live.flv'],{stdio:'inherit'});await zz(1500);
c.send('liveurl '+encodeURIComponent('rtmp://10.0.2.2:1935/live'));c.send('livekey kunci');c.send('scoreon 1');c.send('point a 3');c.send('clock start');c.send('ticker '+encodeURIComponent('Selamat datang di turnamen antar RT'));c.send('tickeron 1');c.send('text '+encodeURIComponent('Babak final'));c.send('texton 1');
c.send('live 1 landscape');await zz(4000);log('siaran',st.live,st.liveNote,'kunci bocor',JSON.stringify(st).includes('"kunci"'));shot('siaran');c.send('rec 1 landscape');await zz(6000);log('rec',st.rec>0);c.send('rec 0');await zz(3500);log(st.recNote);await zz(3000);log('masih siaran',st.live);
c.send('live 0');await zz(3500);log('stop',st.live,'jpeg/h264',n);srv.kill('SIGINT');await zz(1500);
log('flv',sh('ffprobe -v error -count_packets -show_entries stream=codec_name,width,height,nb_read_packets:format=duration -of csv=p=0 /tmp/m/live.flv').trim());log(sh('ffmpeg -v error -y -sseof -2 -i /tmp/m/live.flv -frames:v 1 hasil/siaran.jpg'));log(sh('ffmpeg -v error -i /tmp/m/live.flv -f null - 2>&1').slice(0,500));
const f=adb('shell ls /sdcard/Movies/LiveSwitcher').trim().split(/\s+/).at(-1);adb(`pull /sdcard/Movies/LiveSwitcher/${f} /tmp/m/r.mp4`);log('mp4',sh('ffprobe -v error -show_entries stream=codec_name,nb_frames,duration -of csv=p=0 /tmp/m/r.mp4').trim(),sh('ffmpeg -v error -i /tmp/m/r.mp4 -f null - 2>&1').slice(0,300));log(sh('ffmpeg -v error -y -ss 2 -i /tmp/m/r.mp4 -frames:v 1 hasil/rekam.jpg'));
// siaran ke server mati lalu hidup
c.send('live 1 landscape');await zz(5000);log('server mati',st.live,st.liveNote);c.send('live 0');await zz(2000);
c.send('media play '+id('hijau.jpg'));await zz(1500);reset();c.send('codec jpeg');await zz(500);c.send('layout split');await zz(500);log('gambar',st.sources.find(s=>s.id===200).video,n);c.send('kick 200');await zz(500);log('tutup',st.sources.map(s=>s.id),st.slots);c.send('layout full');
// kamera
await tap('Bagikan dari HP ini');await tap('Kamera belakang',3000);await tap('SELESAI');c.send('slot 0 0');await zz(1500);log('cam',st.sources[0].cam,'info',st.sources[0].info);if(lastJ)fs.writeFileSync('hasil/cam1.jpg',lastJ.subarray(4));
c.send('cam 0 zoom 300');await zz(2000);log(st.sources[0].cam);if(lastJ)fs.writeFileSync('hasil/cam-zoom.jpg',lastJ.subarray(4));c.send('cam 0 torch 1');await zz(800);log(st.sources[0].cam);
await home();c.send('cam 0 facing front');await zz(4000);reset();await zz(2000);log('depan dari latar',st.sources[0].cam,n);if(lastJ)fs.writeFileSync('hasil/cam-depan.jpg',lastJ.subarray(4));
c.send('codec h264');await zz(2000);reset();await zz(5000);dump('cam-h264');await app();shot('panel');
over=true;await tap('Hentikan');await tap('HENTIKAN',6000);
await home();adb(`shell "am start -a android.intent.action.VIEW -d 'liveswitcher://join?host=10.0.2.2&port=18080&pin=123456' id.liveswitcher"`);await zz(5000);shot('gabung');
fs.writeFileSync('hasil/logcat.txt',adb('logcat -d -v brief').split('\n').filter(l=>/UJIREC|liveswitcher|AndroidRuntime|FATAL|MediaMuxer|MPEG4Writer|chromium/i.test(l)).slice(-3000).join('\n'));log('crash',adb('logcat -d -b crash').slice(0,4000));process.exit(0);
