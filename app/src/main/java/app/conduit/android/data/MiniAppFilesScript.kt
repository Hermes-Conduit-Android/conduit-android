package app.conduit.android.data

/**
 * The page side of files, sharing and the clipboard, in Conduit's own viewer.
 *
 * Saving and sharing stream a Blob through the bridge ([MiniAppParse.bridgeScript])
 * one base64 chunk at a time (`file: "save"|"stage"`, `write`, `close`, `abort`),
 * so a large file isn't held in memory or refused. What was shared to the app
 * comes back from `shareIn` as tokens, read in chunks with `read`/`closeRead`.
 * `saveFile`, `sharedIn` and `shareVia` are referenced by the shim's
 * `window.hermes`; [SCRIPT] runs once with the bridge's `b` and `send` in scope.
 */
object MiniAppFilesScript {
    /** Bytes of a file in one bridge message. Base64 turns this into about 683 KB of text. */
    const val CHUNK_BYTES = 512 * 1024

    val SCRIPT = """
        function b64part(blob){return new Promise(function(res,rej){var r=new FileReader();
        r.onload=function(){res(String(r.result).split(',')[1]||'');};r.onerror=function(){rej(new Error("That file can't be read"));};r.readAsDataURL(blob);});}
        function bytes64(s){var b=atob(s),u=new Uint8Array(b.length);for(var i=0;i<b.length;i++)u[i]=b.charCodeAt(i);return u;}
        function streamOut(blob,name,op){
        if(!(blob instanceof Blob))return Promise.reject(new TypeError('Give a File or Blob'));
        name=String(name||blob.name||'file');
        return send({file:op,name:name,type:blob.type||''}).then(function(t){var token=t&&t.token,off=0;
        function step(){if(off>=blob.size)return Promise.resolve();
        var part=blob.slice(off,off+$CHUNK_BYTES);
        return b64part(part).then(function(d){return send({file:'write',token:token,offset:off,data:d});}).then(function(){off+=part.size;return step();});}
        return step().then(function(){return send({file:'close',token:token});}).then(function(r){return {token:token,name:(r&&r.name)||name,size:blob.size};},function(e){
        send({file:'abort',token:token}).then(function(){},function(){});throw e;});});}
        function saveFile(data,name){var b=typeof data==='string'?new Blob([data],{type:'text/plain'}):data;
        return streamOut(b,name||(b&&b.name)||(typeof data==='string'?'file.txt':'file'),'save').then(function(r){return r.name;});}
        function pullFile(token,type){var parts=[];
        function done(){send({file:'closeRead',token:token}).then(function(){},function(){});}
        function go(){return send({file:'read',token:token,size:$CHUNK_BYTES}).then(function(r){
        if(r&&r.data)parts.push(bytes64(r.data));if(!r||r.eof)return parts;return go();});}
        return go().then(function(ps){done();return new Blob(ps,{type:type||''});},function(e){done();throw e;});}
        function sharedIn(){return send({device:'shareIn'}).then(function(v){if(!v)return null;
        var fs=(v.files||[]).map(function(f){return {name:f.name,type:f.type,size:f.size,blob:function(){return pullFile(f.token,f.type);}};});
        return {text:v.text==null?'':String(v.text),files:fs};});}
        function shareVia(d){d=d||{};var text=d.text==null?'':String(d.text),title=d.title==null?'':String(d.title);
        var list=Array.prototype.slice.call(d.files||[]);if(!text&&!title&&!list.length)return Promise.reject(new TypeError('Nothing to share'));
        var tokens=[],p=Promise.resolve();
        list.forEach(function(f){p=p.then(function(){return streamOut(f,f.name||'file','stage').then(function(r){tokens.push(r.token);});});});
        return p.then(function(){return send({file:'share',title:title,text:text,files:tokens});}).then(function(){});}
        function installShare(){try{
        if(!navigator.share)Object.defineProperty(navigator,'share',{configurable:true,value:function(d){return shareVia(d);}});
        if(!navigator.canShare)Object.defineProperty(navigator,'canShare',{configurable:true,value:function(d){return !!d&&(typeof d.text==='string'||typeof d.title==='string'||!!(d.files&&d.files.length));}});
        }catch(e){}}
        function installClipboard(){try{
        if(!navigator.clipboard)Object.defineProperty(navigator,'clipboard',{configurable:true,value:{}});
        Object.defineProperty(navigator.clipboard,'readText',{configurable:true,value:function(){return send({device:'clipboardRead'}).then(function(v){return v==null?'':String(v);});}});
        Object.defineProperty(navigator.clipboard,'writeText',{configurable:true,value:function(t){return send({device:'clipboardWrite',options:{text:String(t==null?'':t)}}).then(function(){});}});
        }catch(e){}}
        function saveLink(t){var h=String(t.getAttribute('href')||t.href||'');if(!/^(blob:|data:)/i.test(h))return false;
        fetch(h).then(function(r){return r.blob();}).then(function(bl){var n=t.getAttribute('download');return saveFile(bl,n&&n!=='true'?n:undefined);}).then(function(){},function(){});return true;}
        function watchDownloads(){document.addEventListener('click',function(e){var t=e.target;
        while(t&&t.nodeType===1&&String(t.tagName).toUpperCase()!=='A')t=t.parentNode;
        if(!t||t.nodeType!==1||!t.hasAttribute('download'))return;
        if(saveLink(t))e.preventDefault();},true);
        try{var oldClick=HTMLAnchorElement.prototype.click;HTMLAnchorElement.prototype.click=function(){
        if(this.hasAttribute&&this.hasAttribute('download')&&!this.isConnected){if(saveLink(this))return;}return oldClick.apply(this,arguments);};}catch(e){}}
        function openRead(kind,ref){return send({file:'openFile',kind:kind,ref:String(ref==null?'':ref)}).then(function(v){
        if(!v||!v.token)throw new Error('That file is no longer there');return pullFile(v.token,v.type||'');});}
        function writeFile(kind,ref,data,name,type){var b=typeof data==='string'?new Blob([data],{type:type||'text/plain'}):data;
        name=name||(b&&b.name)||'file';
        return send({file:'openWrite',kind:kind,ref:String(ref),name:name,type:type||(b&&b.type)||''}).then(function(t){var token=t&&t.token,off=0;
        function step(){if(off>=b.size)return Promise.resolve();var part=b.slice(off,off+$CHUNK_BYTES);
        return b64part(part).then(function(d){return send({file:'write',token:token,offset:off,data:d});}).then(function(){off+=part.size;return step();});}
        return step().then(function(){return send({file:'close',token:token});},function(e){send({file:'abort',token:token}).then(function(){},function(){});throw e;});});}
        function treeApi(kind){return {
        list:function(p){return send({file:'list',kind:kind,path:String(p==null?'':p)}).then(function(v){return (v&&v.items)||[];});},
        read:function(p){return openRead(kind,p);},
        write:function(p,d,n,t){return writeFile(kind,p,d,n,t);},
        remove:function(p){return send({file:'remove',kind:kind,ref:String(p)}).then(function(){return true;});}};}
        function folderOpen(){return send({device:'folder'}).then(function(v){var a=treeApi('folder');a.name=(v&&v.name)||'';return a;});}
        function mediaOpen(kind){return send({device:'media',options:{kind:kind||'all'}}).then(function(v){var list=(v&&v.items)||[];
        list.forEach(function(e){e.blob=function(){return openRead('media',e.id);};});return list;});}
        function allOpen(){return send({device:'allFiles'}).then(function(){return treeApi('all');});}
        if(b){installShare();installClipboard();watchDownloads();}
    """.trimIndent().replace("\n", "")
}
