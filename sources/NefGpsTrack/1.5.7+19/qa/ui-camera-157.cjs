/* Headless Edge using a simulated bridge. All routes and camera responses are synthetic. */
const {chromium}=require('playwright');
const {pathToFileURL}=require('node:url');
const fs=require('node:fs'),path=require('node:path'),assert=require('node:assert/strict');
const root=path.resolve(__dirname,'..');
const out=process.env.TUJI_UI_QA_OUTPUT||path.resolve(root,'../../..','.cache/tuji-1.5.7+19/ui');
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
        platform:'android',active:false,calls:[],shots:[],
        camera:{enabled:false,connected:false,folder:false,canSync:false,status:'尚未直连相机'}
      };
      const q=cameraQA,c=q.camera;
      q.shot=(i,position='sample',source='wifi')=>{
        const {lat,lon,t}=points[i];
        return {t,source,timeSource:source==='wifi'?'event':'exif',name:'DSC_00'+i,position,...(position==='unknown'?{}:{lat,lon})};
      };
      window.demoApi=async(action,args)=>{
        if(action==='state')return {
          platform:q.platform,active:q.active,started:Date.now()-310000,count:q.active?points.length:0,last:q.active?Date.now()-3000:null,mode:1,prefs:{},
          routes:[{id:7,started:start,ended:q.active?null:points.at(-1).t,state:q.active?'recording':'saved',count:points.length,mode:'track',shotCount:q.shots.length}],
          camera:q.platform==='android'?{...c,count:q.shots.length}:undefined
        };
        if(action==='view')return {points,mode:'track',smoothing:q.active?'pending':'saved',shots:[...q.shots]};
        q.calls.push({action,args});
        if(q.fail)throw new Error('已断开，请重新连接。');
        if(action==='camera-connect')Object.assign(c,{connected:true,canSync:true,model:'NIKON Z fc',status:'已连接Z fc'});
        if(action==='camera-disconnect')Object.assign(c,{connected:false,canSync:false,status:'已断开'});
        if(action==='camera-sync')c.status='时间已同步';
        if(action==='camera-toggle')c.enabled=args.enabled;
        if(action==='camera-folder')Object.assign(c,{folder:true,folderName:'SnapBridge',folderStatus:'已选择下载文件夹'});
        if(action==='camera-forget')Object.assign(c,{folder:false,folderName:'',folderStatus:''});
        if(action==='camera-rescan'){
          if(args.id!==7)throw new Error('Wrong route');
          if(q.delay)await new Promise(r=>setTimeout(r,250));
          if(q.shots.some(s=>s.source==='snapbridge'))return {added:0};
          q.shots.push(q.shot(11,'estimated','snapbridge'));
          return {added:1};
        }
        return {};
      };
    },{fixture});
    await page.goto(pathToFileURL(path.join(root,'shared/ui/index.html')).href);
    await el('#camera-open').waitFor();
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
      if(width===320){
        check(await el('#camera-open').evaluate(e=>e.getBoundingClientRect().bottom<document.querySelector('aside').getBoundingClientRect().top),'Camera link clears bottom navigation at 320×620');
        await shot('camera-record-320');
      }
      await el('#camera-open').click();
      check(await el('#camera').evaluate(e=>e.scrollWidth===e.clientWidth&&e.clientWidth===e.offsetWidth-2),'Dialog fits at '+width);
      if(width===320)await shot('camera-dialog-320');
      await el('#camera-close').click();
    }
    await page.setViewportSize({width:320,height:470});
    check(await el('#record').evaluate(e=>{e.scrollTop=250;return e.scrollTop>0;}),'Scroll gestures still have a scrollable page');
    await el('#camera-open').click();
    check(await el('#camera').evaluate(e=>{e.scrollTop=200;return e.scrollTop>0;}),'Short screens can reach the last camera action');
    await page.evaluate(()=>handleNativeBack());
    check(await el('#camera').isHidden(),'System back closes camera panel');
    await page.setViewportSize({width:390,height:844});
    await el('#record').evaluate(e=>e.scrollTop=0);
    await el('#camera-open').click();
    await shot('camera-dialog-390');
    await el('#camera-snapbridge').click();
    check(await el('#camera-connect').isVisible()&&await el('#camera-sync').isHidden(),'Opening SnapBridge never implies a successful connection');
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
    await el('#camera-toggle').focus();await page.keyboard.press('Space');
    check(await el('#camera-toggle').isChecked(),'Keyboard enables shutter marking');
    await el('#camera-folder').click();
    check(await el('#camera-folder-name').textContent()==='SnapBridge','Folder grant visible');
    await shot('camera-linked-390');
    await page.evaluate(async()=>{cameraQA.camera.canSync=false;await refresh();});
    check(await el('#camera-sync').isDisabled(),'Read-only clock stays disabled');
    await page.evaluate(()=>cameraQA.fail=true);
    await el('#camera-toggle').click();
    check(await el('#camera-toggle').isChecked()&&await el('#camera-error').isVisible(),'Failed toggle restores confirmed state and shows an error');
    await page.evaluate(()=>cameraQA.fail=false);
    await el('#camera-close').click();
    check(await el('.mode-grid').isHidden()&&(await el('#camera-cadence').textContent()).includes('2秒'),'Camera cadence replaces normal timing options');
    check((await el('#camera-restore').textContent()).includes('拍摄优先'),'The stored photo cadence is shown for later restoration');
    await page.evaluate(async()=>{
      const q=cameraQA;q.active=true;
      q.shots=[q.shot(0),q.shot(7,'unknown'),q.shot(14,'estimated')];
      await refresh();
    });
    check((await el('#camera-summary').textContent()).includes('3张'),'Recording summary includes all shutter events');
    await shot('camera-recording-390');
    await el('[data-page=library]').click();
    check((await el('.route-meta').textContent()).includes('快门3次'),'Route card shows shutter count');
    await el('.route-card .actions button').first().click();
    await el('#shot-review').waitFor();
    check(await el('#shot-picker option').count()===3&&await el('.shot-pin').count()===2,'Unknown position remains in the list without a fabricated marker');
    check(await el('#camera-rescan').isHidden(),'Cannot rescan active recording');
    check(await fits('#shot-review')&&await fits('.map-card'),'Route viewer and shot details centered');
    await page.evaluate(async()=>{cameraQA.shots.push(cameraQA.shot(16));await refresh();});
    check(await el('#shot-picker option').count()===4&&await el('.shot-pin').count()===3,'Live view refreshes additional shots');
    await el('#shot-picker').selectOption('1');
    check((await el('#shot-detail').textContent()).includes('无可用定位'),'Unlocated shot explained');
    await el('#node-picker').selectOption('1');
    check(await el('.shot-pin').count()===1,'Timeline hides future photo markers');
    await el('#shot-picker').selectOption('2');
    check(await el('.shot-pin').count()===2&&(await el('#shot-detail').textContent()).includes('估算位置'),'Shot selection advances the timeline and labels estimates');
    await page.evaluate(async()=>{cameraQA.active=false;cameraQA.camera.enabled=false;await refresh();});
    await el('#camera-rescan').click();
    await page.waitForFunction(()=>document.querySelector('#shot-picker').length===5);
    check((await el('#shot-detail').textContent()).includes('估算位置'),'Rescan works with automatic marking disabled');
    await el('#shot-picker').selectOption('2');
    check((await el('#shot-detail').textContent()).includes('SnapBridge'),'Folder shot records its origin');
    await page.waitForTimeout(350);
    await el('#notice').evaluate(e=>e.hidden=true);
    await el('.map-card').evaluate(e=>e.scrollIntoView());
    await shot('camera-review-390');
    await page.evaluate(()=>cameraQA.delay=true);
    await el('#camera-rescan').click();
    await page.evaluate(()=>handleNativeBack());
    await page.waitForTimeout(380);
    check(await el('#library').isVisible(),'Late rescan callback cannot reopen the route');
    await el('[data-page=record]').click();await el('#camera-open').click();
    check(await el('.mode-grid').isVisible()&&await el('#camera-cadence').isHidden(),'Normal cadence returns when marking is disabled');
    await el('#camera-forget').click();
    check(await el('#camera-folder-info').isHidden(),'Folder release is reflected in the dialog');
    await el('#camera-disconnect').click();
    check(await el('#camera-connect').isVisible()&&await el('#camera-sync').isHidden(),'Disconnect clears direct controls');
    await el('#camera-close').click();
    await page.setViewportSize({width:1280,height:900});
    await page.evaluate(async()=>{cameraQA.platform='windows';await refresh();await openRoute(7);});
    await page.waitForTimeout(800);
    check(await el('#camera-rescan').isHidden()&&await el('#shot-picker option').count()===5,'Desktop can inspect imported shot metadata but cannot rescan');
    check(await el('#viewer').evaluate(e=>getComputedStyle(e).scrollbarWidth==='auto'),'Windows keeps its scrollbars');
    await shot('camera-review-desktop');
    check(errors.length===0,'No browser errors');
  }finally{await browser.close();}
})().catch(e=>{errors.push(e.stack);console.error(e);process.exitCode=1;}).finally(()=>{
  fs.writeFileSync(path.join(out,'ui-camera-157.json'),JSON.stringify({checks,errors,passed:!errors.length},null,2));
  console.log(JSON.stringify({checks:checks.length,errors:errors.length}));
});
