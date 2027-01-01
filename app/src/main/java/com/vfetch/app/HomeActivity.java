package com.vfetch.app;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.webkit.*;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import java.io.*;
import java.util.concurrent.*;
import org.json.JSONObject;

/** The WebView renders the local UI only. Extraction and media work stay on the device. */
public final class HomeActivity extends Activity {
    private static final String PREFS="vfetch_prefs", FOLDER="save_folder_uri";
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private WebView browser;
    private Uri folder;
    private boolean busy;
    private String pending;
    private volatile boolean closed;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(0xff18111c);
        getWindow().setNavigationBarColor(0xff18111c);
        String saved=getSharedPreferences(PREFS,0).getString(FOLDER,null);
        for(UriPermission p:getContentResolver().getPersistedUriPermissions()) {
            if(p.isWritePermission() && p.getUri().toString().equals(saved)) folder=p.getUri();
        }
        browser=new WebView(this);
        browser.setBackgroundColor(0xff18111c);
        WebSettings settings=browser.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        browser.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view,String url) {return true;}
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest req) {return true;}
        });
        browser.addJavascriptInterface(new Actions(),"VFetch");
        setContentView(browser);
        try(InputStream in=getAssets().open("home.html")) {
            ByteArrayOutputStream body=new ByteArrayOutputStream();
            byte[] b=new byte[8192];
            int n;
            while((n=in.read(b))>0) body.write(b,0,n);
            browser.loadDataWithBaseURL("https://vfetch.invalid/",body.toString("UTF-8"),"text/html","UTF-8",null);
        } catch(IOException e) {throw new IllegalStateException(e);}
    }

    @Override protected void onDestroy() {
        closed=true;
        worker.shutdown();
        browser.removeJavascriptInterface("VFetch");
        browser.destroy();
        super.onDestroy();
    }
    private void js(String code) {
        runOnUiThread(()->{if(!closed) browser.evaluateJavascript(code,null);});
    }
    private void tellFolder() {
        String name="";
        if(folder!=null) {
            String id=DocumentsContract.getTreeDocumentId(folder);
            name=id.substring(Math.max(id.lastIndexOf('/'),id.lastIndexOf(':'))+1);
            if(name.isEmpty()) name="Device storage";
        }
        js("setFolder("+JSONObject.quote(name)+")");
    }
    private void chooseFolder() {
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION
                       | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        startActivityForResult(intent,41);
    }
    @Override protected void onActivityResult(int code,int result,Intent data) {
        super.onActivityResult(code,result,data);
        if(code!=41) return;
        String resume=pending;
        pending=null;
        if(result!=RESULT_OK || data==null || data.getData()==null) {
            if(resume!=null) js("failed('Choose a folder to save downloads.')");
            return;
        }
        folder=data.getData();
        try {
            getContentResolver().takePersistableUriPermission(folder,data.getFlags()&3);
            getSharedPreferences(PREFS,0).edit().putString(FOLDER,folder.toString()).apply();
        } catch(SecurityException ignored) { /* Some providers grant session access only. */ }
        tellFolder();
        if(resume!=null) start(resume);
    }

    public final class Actions {
        @JavascriptInterface public void ready() {runOnUiThread(()->tellFolder());}
        @JavascriptInterface public void folder() {runOnUiThread(()->{if(!busy) chooseFolder();});}
        @JavascriptInterface public void paste() {
            runOnUiThread(()->{
                ClipboardManager cm=(ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
                ClipData clip=cm.getPrimaryClip();
                if(clip!=null && clip.getItemCount()>0 && clip.getItemAt(0).getText()!=null)
                    js("pasted("+JSONObject.quote(clip.getItemAt(0).getText().toString())+")");
                else js("failed('Copy a link first.')");
            });
        }
        @JavascriptInterface public void request(String payload) {runOnUiThread(()->start(payload));}
    }
    public final class Media {
        private final File directory;
        private final Uri destination;
        Media(File directory,Uri destination) {
            this.directory=directory;
            this.destination=destination;
        }
        public boolean isClosed() {return closed;}
        public void save(String path,String name)throws IOException {
            File media=new File(path).getCanonicalFile();
            File parent=media.getParentFile();
            File root=directory.getCanonicalFile();
            if(parent==null || !(root.equals(parent) || root.equals(parent.getParentFile())))
                throw new IOException("Invalid output path.");
            HomeActivity.this.save(media,destination,name);
        }
        public void progress(String message,int percent) {
            js("progress("+JSONObject.quote(message)+","+percent+")");
        }
        // Keep only one decoder or muxer in memory while downloads overlap.
        public synchronized void encode(String in,String out)throws IOException {AndroidMedia.encode(in,out);}
        public synchronized void merge(String video,String audio,String out)throws IOException {AndroidMedia.merge(video,audio,out);}
    }
    private void start(String payload) {
        if(busy || closed) return;
        try {
            String action=new JSONObject(payload).getString("action");
            if(("download".equals(action) || "downloadAll".equals(action)) && folder==null) {
                pending=payload;
                chooseFolder();
                return;
            }
        } catch(Exception e) {js("failed('Could not start this request.')"); return;}
        busy=true;
        final Uri destination=folder;
        worker.execute(()->{
            File dir=new File(getCacheDir(),"vfetch-"+System.nanoTime());
            String reply;
            try {
                if(!dir.mkdirs()) throw new IOException("No space for temporary files.");
                synchronized(Python.class) {
                    if(!Python.isStarted()) Python.start(new AndroidPlatform(getApplicationContext()));
                }
                Media listener=new Media(dir,destination);
                String json=Python.getInstance().getModule("android_bridge")
                    .callAttr("request",payload,dir.getAbsolutePath(),listener).toString();
                JSONObject result=new JSONObject(json);
                if(result.has("path")) {
                    listener.progress("Saving file",-1);
                    listener.save(result.getString("path"),result.getString("name"));
                    result.remove("path");
                }
                reply="receive("+result.toString()+")";
            } catch(Exception e) {
                String error=e.getMessage();
                reply="failed("+JSONObject.quote(error==null?"Could not finish this request.":error)+")";
            } finally {
                File[] files=dir.listFiles();
                if(files!=null) for(File file:files) file.delete();
                dir.delete();
            }
            final String callback=reply;
            runOnUiThread(()->{busy=false;js(callback);});
        });
    }
    private void save(File src,Uri tree,String name)throws IOException {
        String mime=name.endsWith(".mp3")?"audio/mpeg":name.endsWith(".mkv")?"video/x-matroska":
            name.endsWith(".webm")?"video/webm":"video/mp4";
        Uri parent=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree));
        ContentResolver resolver=getContentResolver();
        Uri target=DocumentsContract.createDocument(resolver,parent,mime,name);
        if(target==null) throw new IOException("Choose a writable save folder.");
        try(InputStream in=new FileInputStream(src);OutputStream out=resolver.openOutputStream(target,"w")) {
            if(out==null) throw new IOException("Folder is not writable.");
            byte[] buf=new byte[131072]; int n;
            while((n=in.read(buf))>0) out.write(buf,0,n);
        } catch(IOException failure) {
            try {DocumentsContract.deleteDocument(resolver,target);} catch(Exception ignored) {}
            throw failure;
        }
    }
}
