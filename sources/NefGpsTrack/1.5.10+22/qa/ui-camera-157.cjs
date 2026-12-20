/* Headless Edge using a simulated bridge. All routes and camera responses are synthetic. */
const {chromium}=require('playwright');
const {pathToFileURL}=require('node:url');
const fs=require('node:fs'),path=require('node:path'),assert=require('node:assert/strict');
const root=path.resolve(__dirname,'..');
const out=process.env.TUJI_UI_QA_OUTPUT||path.resolve(root,'../../..','.cache/tuji-1.5.10+22/ui');
fs.mkdirSync(out,{recursive:true});
const fixture=JSON.parse(fs.readFileSync(path.join(__dirname,'fixture.json'),'utf8'));
const checks=[],errors=[];
function check(value,label){assert.ok(value,label);checks.push(label);}
(async()=>{
  // Keep classic scrollbars enabled. Headless defaults would conceal the old 11px offset.
  const browser=await chromium.launch({headless:true,channel:'msedge',ignoreDefaultArgs:['--hide-scrollbars']});
  try{
    const page=await browser.newPage({viewport:{width:390,height:844},reducedMotion:'reduce'});
    const el=selector=>page.locator(selector);
    const shot=name=>page.screenshot({path:path.join(out,name+'.png')});
    page.setDefaultTimeout(6000);
    page.on('pageerror',e=>errors.push(e.message));
    await page.route('https://tile.openstreetmap.org/**',r=>r.abort());
    await page.addInitScript(({fixture})=>{
      const points=fixture.points.slice(0,18),start=points[0].t;
      window.cameraQA={
        platform:'android',active:false,mode:1,calls:[],shots:[],
        camera:{mode:'wifi',enabled:false,connected:false,canSync:false,status:'未连接',scanning:false,devices:[],battery:-1,canMark:false}
      };
      const q=cameraQA,c=q.camera;
      q.shot=(i,position='sample',source='wifi')=>{
        const {lat,lon,t}=points[i];
        return {t,source,timeSource:source==='wifi'?'event':'exif',name:'DSC_00'+i,position,...(position==='unknown'?{}:{lat,lon})};
      };
      window.demoApi=async(action,args)=>{
        if(action==='state')return {
          platform:q.platform,active:q.active,started:Date.now()-310000,count:q.active?points.length:0,last:q.active?Date.now()-3000:null,mode:q.mode,recovery:q.recovery,job:q.job,prefs:{},
          routes:[{id:7,started:start,ended:q.active?null:points.at(-1).t,state:q.active?'recording':'saved',count:q.empty?0:points.length,mode:'track',shotCount:q.shots.length,shutterMode:q.shutterMode,pendingShots:q.shots.filter(s=>s.fixStatus==='pending').length}],
          camera:q.platform==='android'?{...c,count:q.shots.length}:undefined
        };
        if(action==='view')return {shutterMode:q.shutterMode,points:q.empty?[]:points,mode:'track',smoothing:q.active?'pending':'saved',shots:structuredClone(q.shots)};
        q.calls.push({action,args});
        if(q.fail)throw new Error('已断开，请重新连接。');
        if(action==='mode'){
          if(![1,2].includes(args.value))throw Error('Unexpected cadence');
          q.mode=args.value;c.enabled=args.value===2;
          if(c.enabled&&q.active)q.shutterMode=true;
        }
        if(action==='camera-connect')Object.assign(c,{connected:true,canSync:true,model:'NIKON Z fc',canMark:true,canImport:true,status:'已连接Z fc · 已自动校时'});
        if(action==='camera-mode'||action==='camera-disconnect'){
          if(q.modeDelay)await new Promise(r=>setTimeout(r,120));
          Object.assign(c,{mode:args.mode||c.mode,connected:false,busy:false,canSync:false,canImport:false,canMark:false,scanning:false,devices:[],battery:-1,status:'未连接'});
        }
        if(action==='camera-scan'){
          if(q.noPermission)throw new Error('请允许访问附近的设备。');
          Object.assign(c,{scanning:true,status:'正在搜索附近的相机…',devices:[
            {id:'first',name:'NIKON Z fc 001',rssi:-58},{id:'second',name:'NIKON Z fc 002',rssi:-72}
          ]});
        }
        if(action==='camera-ble-connect'){
          if(!c.devices.some(d=>d.id===args.id))throw new Error('Wrong device');
          Object.assign(c,{scanning:false,connected:true,canSync:true,canMark:false,battery:76,model:'NIKON Z fc',status:'已通过蓝牙连接'});
        }
        if(action==='camera-sync')c.status='时间已同步';
        if(action==='camera-import'){
          if(args.id!==7||!c.connected||!c.canImport||q.active)throw new Error('Invalid camera import');
          q.shots.push({...q.shot(q.longRead?13:12),timeSource:'camera'});
          if(q.longRead){
            Object.assign(c,{busy:true,importing:true,importCount:1});
            return new Promise(resolve=>{q.finish=resolve;});
          }
          return {added:1};
        }
        if(action==='camera-import-cancel'){
          Object.assign(c,{busy:false,importing:false});
          q.finish({added:1,cancelled:true});
        }
        return {};
      };
    },{fixture});
    await page.goto(pathToFileURL(path.join(root,'shared/ui/index.html')).href);
    await el('#camera-open').waitFor();
    check(await page.evaluate(async()=>{
      let waitsForNative=false;
      window.Native={request(id,action){
        waitsForNative=action==='camera-import'&&pending.get(id).timer===null;
        nativeReply(id,{added:0});
      }};
      try{await api('camera-import',{id:7});return waitsForNative;}finally{delete window.Native;}
    }),'Large imports wait for native completion instead of timing out in the WebView');
    await page.waitForFunction(()=>document.fonts.status==='loaded');
    await shot('camera-record-390');
    const fits=async(selector)=>el(selector).evaluate(e=>{
      const r=e.getBoundingClientRect(),parent=document.querySelector('main').getBoundingClientRect();
      return Math.abs(r.left+r.right-parent.left-parent.right)<1&&e.scrollWidth<=e.clientWidth+1;
    });
    for(const width of [320,360,390,412,720,1024]){
      await page.setViewportSize({width,height:620});
      for(const [name,card] of [['library','.page-head'],['settings','.page-head'],['record','.hero']]){
        await page.evaluate(n=>switchPage(n),name);
        check(await fits('#'+name+' '+card)&&await el('#'+name).evaluate(e=>e.clientWidth===e.offsetWidth&&getComputedStyle(e).scrollbarWidth==='none'),
          'Centered '+name+' with no reserved gutter at '+width);
      }
      check(await fits('#camera-open'),'Camera row centered at '+width);
      check(await fits('.mode-grid')&&await el('.mode-grid label').evaluateAll(cards=>cards.length===2&&cards.every(card=>card.clientWidth===cards[0].clientWidth&&card.scrollWidth<=card.clientWidth+1)),'Equal cadence cards fit at '+width);
      if(width===320){
        check(await el('#camera-open').evaluate(e=>e.getBoundingClientRect().bottom<document.querySelector('aside').getBoundingClientRect().top),'Camera link clears bottom navigation at 320×620');
        await shot('camera-record-320');
        await el('#record').evaluate(e=>e.scrollTop=e.scrollHeight);
        await shot('camera-cadence-320');
        await el('#record').evaluate(e=>e.scrollTop=0);
      }
      await el('#camera-open').click();
      check(await el('#camera').evaluate(e=>e.scrollWidth===e.clientWidth&&e.clientWidth===e.offsetWidth-2),'Dialog fits at '+width);
      if(width===320)await shot('camera-dialog-320');
      await el('#camera-close').click();
    }
    await page.setViewportSize({width:320,height:470});
    check(await el('#record').evaluate(e=>{e.scrollTop=250;return e.scrollTop>0;}),'Scroll gestures still have a scrollable page');
    await el('#camera-open').click();
    await page.setViewportSize({width:320,height:300});
    check(await el('#camera').evaluate(e=>{e.scrollTop=200;return e.scrollTop>0;}),'Short screens can reach the last camera action');
    await page.evaluate(()=>handleNativeBack());
    check(await el('#camera').isHidden(),'System back closes camera panel');
    await page.setViewportSize({width:390,height:844});
    await el('#record').evaluate(e=>e.scrollTop=0);
    await el('#camera-open').click();
    await shot('camera-dialog-390');
    check(await el('#camera-mode-wifi').isChecked()&&await el('#camera-scan').isHidden(),'Wi-Fi mode starts without Bluetooth actions');
    check((await el('#camera-sync-note').innerText()).includes('每次连接成功后自动校时一次')&&await el('#camera-sync').isHidden(),'Auto-sync on connection is explained before linking');
    await el('#camera-wifi').click();
    await page.evaluate(async()=>{cameraQA.camera.busy=true;await refresh();});
    check(await el('#camera-disconnect').isEnabled()&&await el('#camera-disconnect').textContent()==='取消连接','A pending connection is cancellable');
    await page.evaluate(async()=>{cameraQA.camera.busy=false;window.dispatchEvent(new Event('focus'));});
    await el('#camera-connect').waitFor();
    const connect=await el('#camera-connect').boundingBox();
    await page.mouse.move(connect.x+20,connect.y+20);await page.mouse.down();
    await page.waitForTimeout(1600);
    await page.mouse.up();
    await el('#camera-sync').waitFor();
    check(await page.evaluate(()=>cameraQA.calls.filter(c=>c.action==='camera-connect').length===1),'A press held across automatic refresh invokes connect once');
    check(await el('#camera-sync').isEnabled()&&await el('#camera-disconnect').isVisible(),'Direct connection unlocks time sync');
    await el('#camera-sync').click();
    check(await el('#camera-status').textContent()==='时间已同步','Camera status reflects clock result');
    check(await el('#choice').isHidden()&&await page.evaluate(()=>cameraQA.calls.filter(x=>x.action==='camera-sync').length===1),'Manual sync dispatches once without extra confirmation');
    await shot('camera-linked-390');
    await page.evaluate(async()=>{cameraQA.camera.canSync=false;await refresh();});
    check(await el('#camera-sync').isDisabled(),'Read-only clock stays disabled');
    await el('#camera-close').click();
    check(await el('#cadence-1').isChecked()&&!await el('#cadence-2').isChecked(),'Ten-second mode is the default');
    await page.evaluate(()=>cameraQA.fail=true);
    await el('[for=cadence-2]').click();
    check(await el('#cadence-1').isChecked()&&await el('#notice').isVisible(),'Failed change restores native cadence');
    await page.evaluate(()=>{cameraQA.fail=false;document.querySelector('#notice').hidden=true;});
    await el('#cadence-1').focus();await page.keyboard.press('ArrowLeft');
    check(await el('#cadence-2').isChecked()&&await el('#camera').isHidden()&&await el('.mode-grid .selected').count()===1,'Radio arrow changes to shutter without opening the dialog');
    check((await el('#cadence-hint').textContent()).includes('重新计时')&&(await el('#cadence-hint').textContent()).includes('每30秒'),'Immediate GPS has a restarting 30-second fallback');
    await el('[for=cadence-1]').click();
    await page.evaluate(async()=>{cameraQA.active=true;await refresh();});
    await el('[for=cadence-2]').click();
    check(await page.evaluate(()=>cameraQA.active&&cameraQA.shutterMode&&cameraQA.calls.at(-1).args.value===2),'Switching to shutter while recording keeps capture active');
    await page.evaluate(async()=>{
      const q=cameraQA;
      q.shots=[q.shot(0),q.shot(7,'unknown'),q.shot(14,'estimated')];
      q.recovery='正在恢复定位…';await cameraStateChanged();
    });
    check(await el('#record-status').textContent()==='正在恢复定位…'&&await el('.record-state.recovering').isVisible(),'Recovery overrides normal recording');
    await shot('camera-recovery-390');
    await page.evaluate(async()=>{
      cameraQA.recovery='';
      const bridge=window.demoApi;
      let resolvePoll;
      window.demoApi=async(action,args)=>{
        const reply=await bridge(action,args);
        window.demoApi=bridge;
        await new Promise(resolve=>resolvePoll=resolve);
        return reply;
      };
      const stale=refresh();
      await Promise.resolve();
      Object.assign(cameraQA.camera,{connected:false,canMark:false,canSync:false,canImport:false,status:'相机已断开'});
      await cameraStateChanged();
      resolvePoll();await stale;
    });
    check((await el('#camera-summary').textContent()).includes('未连接')&&(await el('#record-status').textContent()).includes('30秒保底')&&await el('#camera-sync').isHidden(),'Immediate disconnect resists an older in-flight snapshot and falls back to 30 seconds');
    await shot('camera-disconnected-390');
    await el('#camera-open').click();
    await el('#camera-connect').click();
    check((await el('#camera-status').textContent()).includes('自动校时'),'Reconnect result shows automatic clock sync');
    await el('#camera-close').click();
    check((await el('#camera-summary').textContent()).includes('3张'),'Recording summary includes all shutter events');
    await shot('camera-recording-390');
    await el('[data-page=library]').click();
    check((await el('.route-meta').textContent()).includes('快门打点 · 3张'),'Route card shows shutter count');
    await el('.route-card .actions button').first().click();
    await el('#shot-review').waitFor();
    check(await el('#shot-picker option').count()===3&&await el('.shot-pin').count()===2,'Unknown position remains in the list without a fabricated marker');
    check((await el('#view-title').textContent()).includes('快门打点'),'Viewer keeps shutter tag');
    check(await el('#camera-import').isHidden(),'Direct photo import is hidden while recording');
    check(await fits('#shot-review')&&await fits('.map-card'),'Route viewer and shot details centered');
    await page.evaluate(async()=>{cameraQA.shots.push(cameraQA.shot(16));await refresh();});
    check(await el('#shot-picker option').count()===4&&await el('.shot-pin').count()===3,'Live view refreshes additional shots');
    await el('#shot-picker').selectOption('1');
    check((await el('#shot-detail').textContent()).includes('无可用定位'),'Unlocated shot explained');
    await el('#node-picker').selectOption('1');
    check(await el('.shot-pin').count()===1,'Timeline hides future photo markers');
    await el('#shot-picker').selectOption('2');
    check(await el('.shot-pin').count()===2&&(await el('#shot-detail').textContent()).includes('估算位置'),'Shot selection advances the timeline and labels estimates');
    await page.evaluate(async()=>{cameraQA.active=false;await refresh();});
    await page.setViewportSize({width:320,height:620});
    check(await fits('#shot-review')&&await el('#camera-import').isEnabled(),'Camera import fits at 320px');
    await page.setViewportSize({width:390,height:844});
    await page.evaluate(async()=>{cameraQA.shots.push(cameraQA.shot(11,'estimated','snapbridge'));await refresh();});
    await el('#shot-picker').selectOption('2');
    check((await el('#shot-detail').textContent()).includes('照片 · 照片时间'),'Old local photo marks do not advertise a companion app');
    await el('.map-card').evaluate(e=>e.scrollIntoView());
    await shot('camera-review-390');
    await page.evaluate(()=>openRoute(7));
    check(await el('#camera-import').isVisible(),'Direct camera import available after stopping');
    await el('#camera-import').click();
    const description=await el('#choice-body').textContent();
    check(description.includes('已对齐')&&description.includes('不下载原片')&&description.includes('至'),'Confirmation covers clock, route window and metadata-only reads');
    await shot('camera-import-confirm-390');
    await el('#decline').click();
    check(await page.evaluate(()=>!cameraQA.calls.some(c=>c.action==='camera-import')),'Cancel does not read the camera');
    await el('#camera-import').click();
    await el('#accept').click();
    await page.waitForFunction(()=>document.querySelector('#shot-picker').length===6);
    check((await el('#notice').textContent()).includes('已补录1张')&&await el('.shot-pin').count()===5,'Direct camera import refreshes count, map and result');
    await page.evaluate(()=>{cameraQA.longRead=true;document.querySelector('#notice').hidden=true;});
    await el('#camera-import').click();
    await el('#accept').click();
    await el('#shot-progress').waitFor();
    check((await el('#shot-progress').textContent()).includes('已新增1张')&&await el('#camera-import').isEnabled(),'Import count and cancel remain interactive while the native card reader is busy');
    await el('.map-card').evaluate(e=>e.scrollIntoView());
    await shot('camera-import-progress-390');
    await el('#camera-import').click();
    await page.waitForFunction(()=>document.querySelector('#shot-picker').length===7);
    check((await el('#notice').textContent()).includes('已取消')&&await el('#shot-progress').isHidden(),'Cancellation preserves already imported shots');
    await el('#notice').evaluate(e=>e.hidden=true);
    await page.evaluate(async()=>{cameraQA.camera.canImport=false;await refresh();});
    check(await el('#camera-import').isHidden(),'Unavailable camera import is hidden immediately');
    await el('[data-page=record]').click();await el('#camera-open').click();
    await el('#camera-disconnect').click();
    check(await el('#camera-connect').isVisible()&&await el('#camera-sync').isHidden(),'Disconnect clears direct controls');
    await el('#camera-mode-wifi').focus();
    await page.keyboard.press('ArrowRight');
    await el('#camera-scan').waitFor();
    check(await el('#camera-mode-ble').isChecked()&&await el('#camera-wifi').isHidden(),'Keyboard selects Bluetooth without Wi-Fi controls');
    await el('#camera-close').click();await el('#camera-open').click();
    check(await el('#camera-mode-ble').isChecked()&&await el('#camera-connect').isHidden(),'Reopening uses the mode returned by native state');
    await el('#camera-bluetooth').click();
    check(await page.evaluate(()=>cameraQA.calls.at(-1).action==='camera-bluetooth'),'Bluetooth settings dispatch independently');
    check((await el('#camera-instructions').textContent()).includes('验证码'),'Scan instructions cover pairing code verification');
    await shot('camera-ble-390');
    await page.evaluate(()=>cameraQA.noPermission=true);
    await el('#camera-scan').click();
    check(await el('#camera-error').isVisible()&&await el('#camera-scan').isEnabled(),'Denied scan permission leaves a retry path');
    await page.evaluate(()=>cameraQA.noPermission=false);
    await el('#camera-scan').click();
    check(await el('#camera-devices button').count()===2&&await el('#camera-disconnect').textContent()==='停止搜索','Scan lists nearby devices and can be stopped');
    await shot('camera-ble-scan-390');
    await el('#camera-disconnect').click();
    check(await el('#camera-scan').isEnabled()&&await el('#camera-devices').isHidden(),'Stop scan clears obsolete actions');
    await el('#camera-scan').click();
    await page.setViewportSize({width:320,height:620});
    await page.evaluate(async()=>{
      cameraQA.camera.devices.push({id:'third',name:'<img src=x>超长名称'.repeat(6),rssi:null});await refresh();
    });
    check(await el('#camera-devices img').count()===0&&(await el('#camera-devices').textContent()).includes('<img src=x>')&&
      await el('#camera').evaluate(e=>e.scrollWidth===e.clientWidth),'Names are inert text and long names wrap at 320px');
    await page.evaluate(async()=>{cameraQA.camera.devices.pop();await refresh();});
    await shot('camera-ble-scan-320');
    await page.setViewportSize({width:390,height:844});
    const row=await el('#camera-devices button').first().boundingBox();
    await page.mouse.move(row.x+20,row.y+20);await page.mouse.down();
    await page.evaluate(async()=>{cameraQA.camera.devices.reverse()[1].rssi=-68;await refresh();});
    await page.mouse.up();
    await el('#camera-sync').waitFor();
    check(await page.evaluate(()=>cameraQA.calls.at(-1).args.id==='first'),'Signal updates and response reordering preserve the tapped device ID');
    check((await el('#camera-battery').textContent()).includes('76%')&&await el('#camera-devices').isHidden(),'Connected battery readout replaces scan results');
    check((await el('#camera-switch-note').textContent()).includes('未提供拍摄通知'),'BLE without a shot event is not labelled as live marking');
    await page.evaluate(async()=>{Object.assign(cameraQA.camera,{btPhase:'待传清单已接通',btHints:2,btShots:3,canMark:true});await refresh();});
    check((await el('#camera-switch-note').textContent()).includes('提示2次，核实3张')&&(await el('#camera-status').textContent()).includes('待传清单已接通'),'Bluetooth hints and verified images are separate');
    await shot('camera-ble-linked-390');
    await page.evaluate(async()=>{Object.assign(cameraQA.camera,{btPhase:'',canMark:false});await refresh();});
    await el('#camera-sync').click();
    check(await el('#camera-status').textContent()==='时间已同步','Bluetooth manual sync uses the same bridge');
    await page.evaluate(async()=>{
      Object.assign(cameraQA.camera,{canSync:false,battery:-1,enabled:true});
      cameraQA.active=true;await refresh();
    });
    check(await el('#camera-sync').isDisabled()&&await el('#camera-battery').isHidden(),'Unsupported clock and unknown battery are not reported as successful');
    check((await el('#cadence-hint').textContent()).includes('蓝牙未接入')&&(await el('#cadence-hint').textContent()).includes('每30秒'),'A marking preference alone does not imply BLE support');
    await el('[for=camera-mode-wifi]').click();
    check(await el('#camera-connect').isVisible()&&await el('#camera-sync').isHidden()&&await page.evaluate(()=>cameraQA.active&&!cameraQA.camera.connected),'Switching leaves the track active and disconnects the old link');
    await el('#camera-connect').click();
    await el('[for=camera-mode-ble]').click();
    check(await el('#camera-scan').isEnabled()&&await page.evaluate(()=>cameraQA.active&&!cameraQA.camera.connected),'Wi-Fi to Bluetooth is independent of the recording service');
    await el('#camera-scan').click();
    await el('[for=camera-mode-wifi]').click();
    check(await el('#camera-devices').isHidden()&&await el('#camera-scan').isHidden(),'Mode change during scan drops stale Bluetooth options');
    await page.evaluate(async()=>{
      cameraQA.modeDelay=true;
      for(const mode of ['ble','wifi'])document.querySelector('#camera-mode-'+mode).click();
    });
    await page.waitForTimeout(340);
    check(await el('#camera-mode-wifi').isChecked()&&await el('#camera-connect').isVisible(),'Rapid reversal settles on the most recent selected transport');
    await page.evaluate(async()=>{cameraQA.active=false;await refresh();});
    await el('#camera-close').click();
    await page.evaluate(async()=>{
      const q=cameraQA;
      q.saved=q.shots;q.empty=true;q.shots=[];await refresh();
      switchPage('library');
    });
    check(await el('#routes .shutter-badge').innerText()==='快门打点 · 0张','Android route tag survives a session without captures');
    await shot('camera-library-390');
    await page.evaluate(()=>openRoute(7));
    check(await el('#shot-count').innerText()==='0张'&&await el('#viewer .review').isHidden()&&await el('.map-card').isHidden(),'Empty shutter session has no fictitious position or timeline');
    await page.evaluate(async()=>{
      const q=cameraQA;
      q.shots=['timeout','failed','pending'].map((fixStatus,i)=>({...q.shot(i,'unknown'),fixStatus}));
      await cameraStateChanged();
    });
    check(await el('#export-view').isDisabled()&&(await el('#shot-detail').textContent()).includes('GPS定位中'),'Pending measurement disables export');
    await el('#shot-picker').selectOption('0');
    check((await el('#shot-detail').textContent()).includes('定位超时')&&await el('.shot-pin').count()===0,'Timed-out GPS creates no fake marker');
    await el('#shot-picker').selectOption('1');
    check((await el('#shot-detail').textContent()).includes('定位失败'),'Failed measurement carries its reason');
    await el('#shot-picker').selectOption('2');
    await page.evaluate(()=>{
      const q=cameraQA,s=q.shots[2],t=s.t;
      Object.assign(s,{fixStatus:'ok',position:'fix',receivedMs:t+255,timeSource:'camera',
        fix:{lat:31.1234567,lon:120.7654321,t:t+567,alt:7.4,hacc:2.5,altAccuracy:3.8}});
    });
    await el('.shot-pin').waitFor();
    const fixText=await el('#shot-detail').textContent();
    check(['快门实测','.567','收到通知','.255','31.1234567','120.7654321','海拔7.4米','水平精度2.5米','海拔精度3.8米'].every(s=>fixText.includes(s)),'Polling updates an unchanged shot count with measured time, GPS and accuracy');
    check(await el('#export-view').isEnabled()&&await el('.shot-pin.estimated').count()===0,'Successful measured shot renders a solid GPS pin');
    await shot('camera-fix-390');
    await page.evaluate(async()=>{
      const q=cameraQA,s=q.shots[2];q.shots.push({...s,t:s.t+1,name:'DSC_0004',fixStatus:'shared',fix:{...s.fix,alt:null,altAccuracy:null}});
      await cameraStateChanged();
    });
    await el('#shot-picker').selectOption('3');
    check((await el('#shot-detail').textContent()).includes('海拔未知')&&(await el('#shot-detail').textContent()).includes('共用定位'),'Shared GPS does not invent a missing altitude');
    await page.evaluate(async()=>{cameraQA.shots.length=2;await cameraStateChanged();});
    await el('#export-view').click();
    check(await el('.map-card').isHidden()&&await page.evaluate(()=>cameraQA.calls.at(-1).action==='export'),'Shot-only routes without GPS can still be exported');
    await page.evaluate(async()=>{cameraQA.shots=cameraQA.saved;cameraQA.empty=false;await refresh();});
    await page.setViewportSize({width:1280,height:900});
    await page.evaluate(async()=>{cameraQA.platform='windows';await refresh();await openRoute(7);});
    await page.waitForTimeout(800);
    check(await el('#camera-import').isHidden()&&await el('#shot-picker option').count()===7,'Desktop can inspect imported shot metadata but cannot rescan');
    check(await el('#viewer').evaluate(e=>getComputedStyle(e).scrollbarWidth==='auto'),'Windows keeps its scrollbars');
    await shot('camera-review-desktop');
    await page.evaluate(async()=>{switchPage('library');cameraQA.shots=[];await refresh();});
    check((await el('#routes .shutter-badge').innerText()).includes('0张')&&await el('#track-picker .shutter-badge').count()===1,'Windows shows shutter mode in the library and track picker even for zero shots');
    await shot('camera-library-desktop');
    await page.evaluate(async()=>{
      const q=cameraQA;
      switchPage('photos');
      const points=['shutter-fix','interpolated','shutter-sample','shutter-estimated','single'].map((method,i)=>({
        ...q.shot(i*3),n:i+1,relative:'DSC_000'+i+'.NEF',track:'12月19日',method,
        locationSource:method.startsWith('shutter-')?'快门匹配':i===1?'轨迹估算':''
      }));
      q.job={status:'模拟完成',points,written:points,tracks:[],rows:points.map(p=>[String(p.n),p.relative,p.track,p.locationSource||'单点','—'])};
      await refresh();
    });
    check((await el('#photo-rows').innerText()).includes('快门匹配')&&(await el('#photo-rows').innerText()).includes('轨迹估算'),'Preview retains location-source labels');
    const methods=await el('#written-rows tr td:last-child').allInnerTexts();
    check(['快门匹配 · 快门实测','轨迹估算 · 平滑曲线插值','快门匹配 · 定位点','快门匹配 · 估算位置','单点固定位置'].every((v,i)=>v===methods[i]),'Written rows show the actual method and preserve ordinary single-point labels');
    await el('#photo-map-panel').evaluate(e=>e.scrollIntoView({block:'center'}));
    await page.waitForTimeout(800);
    check(await el('.photo-pin.shutter').count()===3&&await el('.photo-pin.estimated').count()===1&&(await el('#photo-map-summary').innerText()).includes('轨迹估算1张'),'Map differentiates shutter matches and continuous estimates');
    await shot('camera-match-desktop');
    await page.evaluate(()=>{pickSpot(1);pickSpot(2);});
    check(await el('.photo-pin.shutter').count()===3&&await el('.photo-pin.estimated.picked').count()===1,'Location source survives selection changes');
    await el('#written-panel').evaluate(e=>e.scrollIntoView({block:'center'}));
    await shot('camera-written-desktop');
    await page.evaluate(async()=>{delete cameraQA.shutterMode;switchPage('library');await refresh();});
    check(await el('#routes .shutter-badge').count()===0,'Older route without a shutter flag keeps its ordinary label');
    check(errors.length===0,'No browser errors');
  }finally{await browser.close();}
})().catch(e=>{errors.push(e.stack);console.error(e);process.exitCode=1;}).finally(()=>{
  fs.writeFileSync(path.join(out,'ui-camera-157.json'),JSON.stringify({checks,errors,passed:!errors.length},null,2));
  console.log(JSON.stringify({checks:checks.length,errors:errors.length}));
});
