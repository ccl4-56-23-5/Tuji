package app.nefgpstrack;
import android.Manifest;
import android.app.*;
import android.os.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.webkit.*;
import android.widget.EditText;
import android.widget.FrameLayout;
import org.json.*;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private static final int REQUEST_CLP_DOCUMENT = 13;
    private static final int REQUEST_DIRECTORY = 14;
    private CameraLink camera;
    private final ExecutorService imports=Executors.newSingleThreadExecutor();
    private boolean pendingSingle;
    private android.window.OnBackInvokedCallback backCallback;
    private boolean webReady;
    private String pendingNoticeTitle,pendingNoticeText;
    private long[] batchIds;
    private WebView web;private long exportId;private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private ClpPasswordStore clpPasswords;
    private AlertDialog clpPasswordDialog;
    private boolean preparingClp;
    static String assetMime(String name) {
        if(name.endsWith(".svg"))return "image/svg+xml";
        if(name.endsWith(".png"))return "image/png";
        if(name.endsWith(".css"))return "text/css";
        if(name.endsWith(".js"))return "application/javascript";
        return name.endsWith(".html")?"text/html":"application/octet-stream";
    }

    @Override public void onCreate(Bundle state){super.onCreate(state);if(state!=null){exportId=state.getLong("exportId");batchIds=state.getLongArray("batchIds");}
        camera=CameraLink.get(this);
        clpPasswords = new ClpPasswordStore(getApplicationContext());
        getWindow().setStatusBarColor(0xfff3f8ff);getWindow().setNavigationBarColor(0xfff3f8ff);getWindow().getDecorView().setSystemUiVisibility(android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        web=new WebView(this);web.setVerticalScrollBarEnabled(false);web.setHorizontalScrollBarEnabled(false);web.setBackgroundColor(0xfff3f8ff);web.getSettings().setJavaScriptEnabled(true);web.getSettings().setDomStorageEnabled(true);web.getSettings().setAllowFileAccess(false);web.getSettings().setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient(){
            @Override public void onPageFinished(WebView view,String url){webReady=true;if(pendingNoticeTitle!=null){String title=pendingNoticeTitle,text=pendingNoticeText;pendingNoticeTitle=null;pendingNoticeText=null;notice(title,text);}}
            @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req){Uri u=req.getUrl();if("app.nefgpstrack.local".equals(u.getHost())){String path=u.getPath();if(path==null||path.contains(".."))return new WebResourceResponse("text/plain","UTF-8",new java.io.ByteArrayInputStream(new byte[0]));try{String name=path.equals("/")?"index.html":path.substring(1);String mime=assetMime(name);return new WebResourceResponse(mime,"UTF-8",getAssets().open("ui/"+name));}catch(Exception e){return new WebResourceResponse("text/plain","UTF-8",new java.io.ByteArrayInputStream(new byte[0]));}}return super.shouldInterceptRequest(v,req);}
            @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest req){return true;}
        });web.addJavascriptInterface(new Bridge(),"Native");android.widget.FrameLayout frame=new android.widget.FrameLayout(this);frame.addView(web,new android.widget.FrameLayout.LayoutParams(-1,-1));frame.setOnApplyWindowInsetsListener((v,insets)->{v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());return insets;});setContentView(frame);web.loadUrl("https://app.nefgpstrack.local/index.html");
        if(Build.VERSION.SDK_INT>=33){backCallback=this::navigateBack;getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,backCallback);}
    }
    @Override protected void onStart(){super.onStart();camera.visible(true);}
    @Override protected void onStop(){camera.visible(false);super.onStop();}
    private void cameraAction(String action){
        if(isFinishing() || isDestroyed())return;
        try{
            switch(action){
                case "camera-sync":
                    new AlertDialog.Builder(this).setTitle("同步相机时间")
                        .setMessage("将用手机本地时间设置Z fc时钟。请确认机身时区与夏令时设置和手机一致。已有照片不会改动。")
                        .setNegativeButton("取消",null).setPositiveButton("同步",(d,w)->camera.sync()).show();
                    break;
                case "camera-wifi":startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));break;
                case "camera-snapbridge":
                    Intent app=getPackageManager().getLaunchIntentForPackage("com.nikon.snapbridge.cmru");
                    if(app==null)notice("未找到SnapBridge","请先安装尼康SnapBridge，或使用Wi-Fi直连。");
                    else startActivity(app);
                    break;
                case "camera-folder":
                    startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                        .putExtra(Intent.EXTRA_LOCAL_ONLY,true), REQUEST_DIRECTORY);
                    break;
            }
        }catch(ActivityNotFoundException | SecurityException e){notice("无法打开","请检查系统设置和应用权限。");}
    }
    private void navigateBack(){if(isFinishing()||isDestroyed())return;web.evaluateJavascript("!!(window.handleNativeBack && window.handleNativeBack())",handled->{if(!"true".equals(handled)&&!isFinishing()&&!isDestroyed())moveTaskToBack(true);});}
    @Override public void onBackPressed(){navigateBack();}
    @Override protected void onSaveInstanceState(Bundle b){b.putLong("exportId",exportId);b.putLongArray("batchIds",batchIds);super.onSaveInstanceState(b);}
    @Override protected void onDestroy(){if(Build.VERSION.SDK_INT>=33&&backCallback!=null)getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);if(clpPasswordDialog!=null)clpPasswordDialog.dismiss();web.removeJavascriptInterface("Native");web.destroy();worker.shutdown();imports.shutdownNow();super.onDestroy();}
    final class Bridge {
        @JavascriptInterface public void request(String token,String action,String input){("camera-rescan".equals(action)?imports:worker).execute(()->{try{JSONObject args=new JSONObject(input),result=new JSONObject();switch(action){
            case "state":XiaomiIsland.probe(MainActivity.this,false);try(TrackDb db=new TrackDb(MainActivity.this)){SharedPreferences p=getSharedPreferences(TrackService.PREFS,MODE_PRIVATE);result.put("camera",camera.state(db)).put("island",XiaomiIsland.status(MainActivity.this)).put("started",p.getLong("recordStarted",0L)).put("platform","android").put("single",p.getBoolean("single",false)).put("active",p.getBoolean(TrackService.KEY_ACTIVE,false)).put("finishing",TrackService.finishing).put("mode",p.getInt(TrackService.KEY_MODE,0)).put("error",p.getString(TrackService.KEY_ERROR,"")).put("count",db.count()).put("last",db.lastTime()).put("routes",db.list());}break;
            case "camera-connect":camera.connect();break;
            case "camera-disconnect":camera.disconnect();break;
            case "camera-toggle":
                camera.enable(args.getBoolean("enabled"));
                if(getSharedPreferences(TrackService.PREFS,MODE_PRIVATE).getBoolean(TrackService.KEY_ACTIVE,false))
                    runOnUiThread(()->startService(new Intent(MainActivity.this,TrackService.class).setAction(TrackService.ACTION_CONFIG)));
                break;
            case "camera-forget":camera.select(null);break;
            case "camera-rescan":result.put("added",camera.rescan(args.getLong("id")));break;
            case "camera-wifi":case "camera-snapbridge":case "camera-folder":case "camera-sync":
                runOnUiThread(()->cameraAction(action));break;
            case "view":try(TrackDb db=new TrackDb(MainActivity.this)){result=db.payload(args.getLong("id"));}break;
            case "delete":try(TrackDb db=new TrackDb(MainActivity.this)){db.delete(args.getLong("id"));}break;
            case "start":finishInterruptedRoute();pendingSingle=false;runOnUiThread(()->requestStart());break;
            case "single":finishInterruptedRoute();pendingSingle=true;runOnUiThread(()->requestStart());break;
            case "stop":runOnUiThread(()->startService(new Intent(MainActivity.this,TrackService.class).setAction(TrackService.ACTION_STOP)));break;
            case "mode":int mode=args.getInt("value");getSharedPreferences(TrackService.PREFS,MODE_PRIVATE).edit().putInt(TrackService.KEY_MODE,mode==1?1:0).apply();if(getSharedPreferences(TrackService.PREFS,MODE_PRIVATE).getBoolean(TrackService.KEY_ACTIVE,false))runOnUiThread(()->startService(new Intent(MainActivity.this,TrackService.class).setAction(TrackService.ACTION_CONFIG)));break;
            case "export-many":
                JSONArray ids=args.getJSONArray("ids");
                long[] selection=new long[ids.length()];
                for(int i=0;i<selection.length;i++)selection[i]=ids.getLong(i);
                if(selection.length>0)runOnUiThread(()->{
                    if(!preparingClp&&exportId==0&&clpPasswordDialog==null){
                        batchIds=selection;
                        beginClpExport(-1);
                    }
                });
                break;
            case "export":
                long id = args.getLong("id");
                runOnUiThread(() -> beginClpExport(id));
                break;
            case "clp-password":
                runOnUiThread(() -> {
                    if (!preparingClp && exportId == 0) showClpPasswordDialog(0, false);
                });
                break;
            case "island-check":XiaomiIsland.probe(MainActivity.this,true);result=XiaomiIsland.status(MainActivity.this);break;
            case "island-diagnose":XiaomiIsland.probe(MainActivity.this,true);result=XiaomiIsland.diagnose(MainActivity.this);break;
            case "island-test":String payload=XiaomiIsland.sendTest(MainActivity.this);result.put("payload",payload).put("status",XiaomiIsland.status(MainActivity.this).getString("status")).put("blockedBy",XiaomiIsland.blockedBy(MainActivity.this));break;
            case "island-business":XiaomiIsland.setBusiness(MainActivity.this,args.optString("value",""));result=XiaomiIsland.status(MainActivity.this);break;
            case "island-toggle":getSharedPreferences(TrackService.PREFS,MODE_PRIVATE).edit().putBoolean("islandEnabled",args.getBoolean("enabled")).apply();if(getSharedPreferences(TrackService.PREFS,MODE_PRIVATE).getBoolean(TrackService.KEY_ACTIVE,false))runOnUiThread(()->startService(new Intent(MainActivity.this,TrackService.class).setAction(TrackService.ACTION_CONFIG)));break;
            case "notification-settings":runOnUiThread(()->{try{startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName()));}catch(Exception e){startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));}});break;
            case "settings":runOnUiThread(()->startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName()))));break;
            case "battery":runOnUiThread(()->{try{startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,Uri.parse("package:"+getPackageName())));}catch(Exception e){startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));}});break;
            default:throw new IllegalArgumentException("未知操作");
        }reply(token,result,null);}catch(Exception e){reply(token,null,e.getMessage());}});}
    }
    private void reply(String token,JSONObject data,String error){runOnUiThread(()->{if(isFinishing()||isDestroyed())return;web.evaluateJavascript("window.nativeReply("+JSONObject.quote(token)+","+(data==null?"null":data.toString())+","+(error==null?"null":JSONObject.quote(error))+")",null);});}
    private void finishInterruptedRoute()throws Exception{
        SharedPreferences p=getSharedPreferences(TrackService.PREFS,MODE_PRIVATE);
        if(TrackService.finishing||p.getBoolean(TrackService.KEY_ACTIVE,false))throw new IllegalStateException("请先结束当前记录");
        // A failed service can leave a recording row after its active flag clears.
        // Save it on the bridge worker before opening an independent new session.
        try(TrackDb db=new TrackDb(this)){long id=db.active();if(id!=0){db.finish();JSONObject old=db.payload(id);if("single".equals(old.optString("mode"))&&old.getJSONArray("points").length()==0)db.delete(id);}}
    }
    private void requestStart(){if(TrackService.finishing||getSharedPreferences(TrackService.PREFS,MODE_PRIVATE).getBoolean(TrackService.KEY_ACTIVE,false))return;if(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION},11);return;}try{startForegroundService(new Intent(this,TrackService.class).setAction(pendingSingle?TrackService.ACTION_SINGLE:TrackService.ACTION_START));if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},12);}catch(Exception e){notice("无法启动",e.getMessage());}}
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results){super.onRequestPermissionsResult(code,permissions,results);if(code==11){if(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED)requestStart();else notice("需要精确定位","请允许精确定位后开始记录。");}}
    private void beginClpExport(long id) {
        if (preparingClp || exportId != 0 || clpPasswordDialog != null || isFinishing() || isDestroyed()) return;
        preparingClp = true;
        worker.execute(() -> {
            try {
                boolean hasPassword = clpPasswords.load() != null;
                runOnUiThread(() -> {
                    preparingClp = false;
                    if (hasPassword) openClpDocument(id);
                    else showClpPasswordDialog(id, false);
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    preparingClp = false;
                    showClpPasswordDialog(id, true);
                });
            }
        });
    }

    private void showClpPasswordDialog(long routeId, boolean recovery) {
        if (clpPasswordDialog != null || isFinishing() || isDestroyed()) return;
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setHint("CLP口令");
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        FrameLayout content = new FrameLayout(this);
        int margin = Math.round(24 * getResources().getDisplayMetrics().density);
        content.setPadding(margin, 0, margin, 0);
        content.addView(field);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("CLP导出口令")
                .setMessage(recovery ? "无法读取已保存的口令。请重新输入与电脑端一致的口令。"
                        : "输入和电脑端一致的CLP口令。保存后，本机导出时会自动使用。")
                .setView(content)
                .setNegativeButton("取消", null)
                .setPositiveButton(routeId == 0 ? "保存" : "保存并继续", null);
        if (routeId == 0) builder.setNeutralButton("清除已保存口令", (dialog, which) -> clearClpPassword());
        AlertDialog dialog = builder.create();
        clpPasswordDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            field.getText().clear();
            clpPasswordDialog = null;
        });
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnShowListener(ignored -> {
            field.requestFocus();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                String password = field.getText().toString();
                if (password.trim().isEmpty()) {
                    field.setError("请输入CLP口令");
                    return;
                }
                preparingClp = true;
                dialog.dismiss();
                worker.execute(() -> saveClpPassword(password, routeId, recovery));
            });
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private void saveClpPassword(String password, long routeId, boolean recovery) {
        try {
            if (recovery) clpPasswords.clear();
            clpPasswords.save(password);
            runOnUiThread(() -> {
                preparingClp = false;
                if (routeId != 0) openClpDocument(routeId);
                else notice("口令已保存", "下次导出时将自动使用。");
            });
        } catch (Exception error) {
            runOnUiThread(() -> {
                preparingClp = false;
                notice("无法保存CLP口令", "请再次输入口令后重试。");
            });
        }
    }

    private void clearClpPassword() {
        preparingClp = true;
        worker.execute(() -> {
            boolean cleared;
            try {
                clpPasswords.clear();
                cleared = true;
            } catch (Exception error) {
                cleared = false;
            }
            final boolean success = cleared;
            runOnUiThread(() -> {
                preparingClp = false;
                if (success) notice("已清除CLP口令", "下次导出时需重新输入。");
                else notice("无法清除CLP口令", "请重试。");
            });
        });
    }

    private void openClpDocument(long id) {
        if (isFinishing() || isDestroyed() || exportId != 0) return;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(id==-1?"application/zip":"application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, id==-1?"Tuji-tracks.zip":"NefGpsTrack-" + id + ".clp");
        exportId = id;
        try {
            startActivityForResult(intent, REQUEST_CLP_DOCUMENT);
        } catch (ActivityNotFoundException error) {
            exportId = 0;
            notice("无法打开文件选择器", "请检查系统文件管理器是否可用。");
        }
    }

    @Override protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if(req==REQUEST_DIRECTORY){
            if(result==RESULT_OK && data!=null && data.getData()!=null){
                try{camera.select(data.getData());}
                catch(RuntimeException e){notice("无法读取目录","请选择允许长期读取的本地SnapBridge照片目录。");}
            }
            return;
        }
        if (req != REQUEST_CLP_DOCUMENT) return;
        long id = exportId;
        final long[] selected=batchIds;
        batchIds=null;
        exportId = 0;
        if (id == 0 || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        preparingClp = true;
        worker.execute(() -> {
            try {
                String password;
                try {
                    password = clpPasswords.load();
                } catch (Exception error) {
                    throw new IllegalStateException("无法读取CLP口令，请在设置中重新保存。");
                }
                if (password == null) throw new IllegalStateException("请先设置CLP口令。");
                if(id==-1){
                    try(java.util.zip.ZipOutputStream zip=new java.util.zip.ZipOutputStream(getContentResolver().openOutputStream(uri,"wt"))){
                        zip.setLevel(0);
                        for(long item:selected){
                            zip.putNextEntry(new java.util.zip.ZipEntry("NefGpsTrack-"+item+".clp"));
                            TrackExport.write(getApplicationContext(),zip,item,password);
                            zip.closeEntry();
                        }
                    }
                    runOnUiThread(()->notice("批量导出完成","共"+selected.length+"条加密路径，解压后即可导入电脑端。"));
                    return;
                }
                long n = TrackExport.export(getApplicationContext(), uri, id, password);
                runOnUiThread(() -> notice("已导出","已保存"+n+"个定位节点（已滤除定位漂移）与原始点；平滑曲线由电脑端生成。"));
            } catch (Exception error) {
                try {
                    getContentResolver().delete(uri, null, null);
                } catch (Exception ignored) {}
                runOnUiThread(() -> notice("导出失败", error.getMessage()));
            } finally {
                runOnUiThread(() -> preparingClp = false);
            }
        });
    }
    private void notice(String title,String text){if(isFinishing()||isDestroyed())return;if(!webReady){pendingNoticeTitle=title;pendingNoticeText=text;return;}web.evaluateJavascript("window.showNativeNotice && window.showNativeNotice("+JSONObject.quote(title)+","+JSONObject.quote(text==null?"":text)+")",null);}
}
