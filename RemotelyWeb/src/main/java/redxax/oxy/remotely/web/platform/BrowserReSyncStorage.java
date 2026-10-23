package redxax.oxy.remotely.web.platform;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import redxax.oxy.remotely.data.flow.ReSyncStorage;
import redxax.oxy.remotely.util.BrowserSafeState;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.platform.browser.BrowserKeyValueStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class BrowserReSyncStorage implements ReSyncStorage {
    private static final Map<String, Map<String, Object>> VALUES = BrowserSafeState.map();
    private static final Map<String, ReSyncStorage> PERSISTENT = BrowserSafeState.map();
    private final KeyValueStore store;
    private final String prefix;
    private final BooleanSupplier authority;
    private final Lease lease;
    private final Database database;
    private final Map<String, Object> values;
    private boolean owned;
    private boolean accountActive = true;
    private long generation;
    private JSObject durable;
    private JSObject staged;
    private JSObject compaction;
    private List<Runnable> commits;
    private Async<Void> loading;
    private Async<Void> tail = Async.completed(null);
    private int pending;

    private BrowserReSyncStorage(String namespace, BooleanSupplier authority) {
        this.authority = authority;
        prefix = "resync:" + (namespace == null ? "" : namespace) + ':';
        store = authority == null ? BrowserKeyValueStore.local("resync:" + (namespace == null ? "" : namespace)) : null;
        values = VALUES.computeIfAbsent(namespace == null ? "" : namespace, ignored -> BrowserSafeState.map());
        database = authority == null ? null : database(prefix);
        lease = authority == null ? null : own(prefix, value -> {
            if (owned != value) {
                invalidate();
                if (!value) database.abort();
            }
            owned = value;
        });
    }

    public static ReSyncStorage fromKey(Object key) {
        return new BrowserReSyncStorage(String.valueOf(key), null);
    }

    public static ReSyncStorage persistent(String namespace, BooleanSupplier authority) {
        Objects.requireNonNull(authority);
        return PERSISTENT.computeIfAbsent(namespace, ignored -> new BrowserReSyncStorage(namespace, authority));
    }

    @Override
    public long generation() {
        return generation;
    }

    @Override
    public Object transactionLock() {
        return authority == null ? ReSyncStorage.super.transactionLock() : this;
    }

    @Override
    public Object mutationStamp(Set<String> bodies) {
        if (authority == null) return ReSyncStorage.super.mutationStamp(bodies);
        requireAccess();
        return generation;
    }

    @Override
    public void requireAccess() {
        if (authority == null) return;
        boolean allowed;
        try {
            allowed = authority.getAsBoolean();
        } catch (RuntimeException failure) {
            allowed = false;
        }
        if (!allowed) {
            if (accountActive) {
                accountActive = false;
                invalidate();
                database.abort();
            }
            throw new SecurityException("Original Browser Account Is Required");
        }
        if (!accountActive) {
            accountActive = true;
            invalidate();
        }
        if (!owned) {
            lease.request();
            throw new IllegalStateException("Resource Storage Is Awaiting Its Original Browser Tab");
        }
    }

    private void invalidate() {
        generation++;
        durable = null;
        loading = null;
        values.clear();
    }

    private boolean admitted(long expected) {
        try {
            requireAccess();
            return expected == generation;
        } catch (RuntimeException failure) {
            return false;
        }
    }

    @Override
    public Async<Void> ready() {
        try {
            requireAccess();
            if (authority == null || durable != null) return Async.completed(null);
            if (loading != null) return observe(loading);
            long expected = generation;
            Async<Void> result = Async.pending();
            loading = result;
            database.load(() -> admitted(expected), (data, error) -> {
                if (loading == result) loading = null;
                if (!admitted(expected)) result.fail(new IllegalStateException("Resource Storage Ownership Changed"));
                else if (error != null) result.fail(new IllegalStateException(error));
                else {
                    durable = data;
                    result.complete(null);
                }
            });
            return observe(result);
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    private static <T> Async<T> observe(Async<T> source) {
        Async<T> result = Async.pending();
        source.whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    @Override
    public <T> Async<T> transactionAsync(Supplier<T> work) {
        Objects.requireNonNull(work);
        if (authority == null) return ReSyncStorage.super.transactionAsync(work);
        if (pending >= 32) return Async.failed(new IllegalStateException("Resource Storage Is Busy"));
        pending++;
        long expected = generation;
        Async<T> result = Async.pending();
        Async<Void> previous = tail;
        Async<Void> next = Async.pending();
        tail = next;
        previous.whenComplete((ignored, previousFailure) -> ready().whenComplete((readyValue, readyFailure) -> {
            if (readyFailure != null || !admitted(expected)) {
                finish(result, next, null, readyFailure == null
                    ? new IllegalStateException("Resource Storage Ownership Changed") : readyFailure);
                return;
            }
            T value;
            JSObject changes = dictionary();
            List<Runnable> actions = new ArrayList<>();
            staged = changes;
            compaction = null;
            commits = actions;
            try {
                value = work.get();
            } catch (RuntimeException failure) {
                staged = null;
                compaction = null;
                commits = null;
                finish(result, next, null, failure);
                return;
            }
            JSObject retained = compaction;
            staged = null;
            compaction = null;
            commits = null;
            if (empty(changes) && retained == null) {
                try {
                    for (Runnable action : actions) action.run();
                    finish(result, next, value, null);
                } catch (RuntimeException failure) {
                    finish(result, next, null, failure);
                }
                return;
            }
            database.commit(changes, retained, () -> admitted(expected), (data, error) -> {
                if (error != null || !admitted(expected)) {
                    finish(result, next, null, new IllegalStateException(error == null
                        ? "Resource Storage Ownership Changed" : error));
                    return;
                }
                merge(durable, changes);
                merge(durable, data);
                try {
                    for (Runnable action : actions) action.run();
                    finish(result, next, value, null);
                } catch (RuntimeException failure) {
                    finish(result, next, null, failure);
                }
            });
        }));
        return result;
    }

    private <T> void finish(Async<T> result, Async<Void> next, T value, Throwable failure) {
        pending--;
        if (failure == null) result.complete(value);
        else result.fail(failure);
        next.complete(null);
    }

    @Override
    public void afterCommit(Runnable action) {
        if (authority == null) action.run();
        else {
            if (commits == null) throw new IllegalStateException("Resource Storage Requires An Asynchronous Transaction");
            commits.add(Objects.requireNonNull(action));
        }
    }

    @Override
    public void compactMutationBodies(Set<String> retained) {
        if (authority == null) return;
        requireAccess();
        if (staged == null) throw new IllegalStateException("Resource Storage Requires An Asynchronous Transaction");
        compaction = dictionary();
        for (String key : retained) put(compaction, prefix + key, "1");
    }

    @JSFunctor
    private interface Ownership extends JSObject { void accept(boolean owned); }

    private interface Lease extends JSObject { void request(); }

    @JSBody(params = {"key", "callback"}, script = """
            var pending = false, owned = false, release = null, active = true;
            function request() {
                if (!active || pending || owned || !window.navigator.locks) return;
                pending = true;
                window.navigator.locks.request(key, {mode:'exclusive', ifAvailable:true}, function(lock) {
                    pending = false;
                    if (!lock || !active) { callback(false); return; }
                    owned = true;
                    callback(true);
                    return new Promise(function(resolve) { release = resolve; });
                }).catch(function() { pending = false; owned = false; callback(false); });
            }
            window.addEventListener('pagehide', function() {
                active = false;
                owned = false;
                callback(false);
                if (release) { var finish = release; release = null; finish(); }
            });
            window.addEventListener('pageshow', function() { active = true; request(); });
            request();
            return {request:request};
            """)
    private static native Lease own(String key, Ownership callback);

    @Override
    public String read(String key) {
        requireAccess();
        if (authority == null) return store.read(key);
        if (durable == null) throw new IllegalStateException("Resource Storage Is Loading");
        return staged != null && contains(staged, key) ? get(staged, key) : get(durable, key);
    }

    @Override
    public void write(String key, String value) {
        requireAccess();
        if (authority == null) store.write(key, value);
        else {
            if (staged == null) throw new IllegalStateException("Resource Storage Requires An Asynchronous Transaction");
            put(staged, Objects.requireNonNull(key), value);
        }
    }

    @Override
    public void remove(String key) {
        write(key, null);
        if (key != null) values.remove(key);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T readObject(String key, Class<T> type) {
        requireAccess();
        Object value = key == null ? null : values.get(key);
        return value == null ? null : (T) value;
    }

    @Override
    public void writeObject(String key, Object value) {
        requireAccess();
        if (key == null) return;
        if (value == null) values.remove(key);
        else values.put(key, value);
    }

    @JSFunctor
    private interface Fence extends JSObject { boolean valid(); }

    @JSFunctor
    private interface Completion extends JSObject { void accept(JSObject data, String error); }

    private interface Database extends JSObject {
        void load(Fence fence, Completion completion);
        void commit(JSObject changes, JSObject retained, Fence fence, Completion completion);
        void abort();
    }

    @JSBody(script = "return Object.create(null);")
    private static native JSObject dictionary();

    @JSBody(params = "values", script = "return Object.keys(values).length===0;")
    private static native boolean empty(JSObject values);

    @JSBody(params = {"values", "key"}, script = "return Object.prototype.hasOwnProperty.call(values,key);")
    private static native boolean contains(JSObject values, String key);

    @JSBody(params = {"values", "key"}, script = "return values[key] == null ? null : values[key];")
    private static native String get(JSObject values, String key);

    @JSBody(params = {"values", "key", "value"}, script = "values[key]=value;")
    private static native void put(JSObject values, String key, String value);

    @JSBody(params = {"values", "changes"}, script = "Object.keys(changes).forEach(function(k){if(changes[k]==null)delete values[k];else values[k]=changes[k];});")
    private static native void merge(JSObject values, JSObject changes);

    @JSBody(params = "prefix", script = """
            var opening = null, active = new Set();
            function open() {
                if (opening) return opening;
                opening = new Promise(function(resolve,reject) {
                    if (!window.indexedDB) { reject(new Error('IndexedDB Is Unavailable')); return; }
                    var settled=false, timer=setTimeout(function() { fail(new Error('Resource Storage Timed Out')); },15000);
                    function fail(error) {
                        if(settled)return;
                        settled=true;
                        clearTimeout(timer);
                        reject(error);
                    }
                    var request = window.indexedDB.open('remotely-resync',1);
                    request.onupgradeneeded = function() { request.result.createObjectStore('values'); };
                    request.onerror = function() { fail(request.error); };
                    request.onblocked = function() { fail(new Error('Resource Storage Is Awaiting Another Browser Tab')); };
                    request.onsuccess = function() {
                        var db = request.result;
                        if(settled) { db.close(); return; }
                        settled=true;
                        clearTimeout(timer);
                        db.onversionchange = function() { db.close(); opening = null; };
                        db.onclose = function() { opening = null; };
                        resolve(db);
                    };
                });
                opening.catch(function() { opening = null; });
                return opening;
            }
            function run(fence,completion,prepare) {
                var done = false, timedOut = false, transaction = null, timer = setTimeout(function() {
                    timedOut = true;
                    if (transaction) {
                        try { transaction.abort(); } catch (ignored) {}
                    } else finish(null,'Resource Storage Timed Out');
                },15000);
                function finish(data,error) {
                    if (done) return;
                    done = true;
                    clearTimeout(timer);
                    completion(data,error);
                }
                open().then(function(db) {
                    if (done) return;
                    if (!fence()) { finish(null,'Resource Storage Ownership Changed'); return; }
                    try {
                        try { transaction = db.transaction('values','readwrite',{durability:'strict'}); }
                        catch (unsupported) { transaction = db.transaction('values','readwrite'); }
                        active.add(transaction);
                        var output = Object.create(null), cleanup = [];
                        transaction.oncomplete = function() {
                            active.delete(transaction);
                            if(transaction.resyncFailure) { finish(null,transaction.resyncFailure); return; }
                            if (!fence()) { finish(null,'Resource Storage Ownership Changed'); return; }
                            cleanup.forEach(function(entry) {
                                try { if(window.localStorage.getItem(prefix+entry[0])===entry[1])window.localStorage.removeItem(prefix+entry[0]); }
                                catch(ignored) {}
                            });
                            finish(output,null);
                        };
                        transaction.onabort = function() {
                            active.delete(transaction);
                            finish(null,timedOut ? 'Resource Storage Timed Out' : transaction.resyncFailure || (transaction.error
                                ? String(transaction.error.message || transaction.error) : 'Resource Storage Was Not Committed'));
                        };
                        prepare(transaction,output,cleanup,fence);
                    } catch(error) {
                        if(transaction)fail(transaction,error);
                        else finish(null,String(error.message || error));
                    }
                }).catch(function(error) { finish(null,String(error.message || error)); });
            }
            function checked(tx,fence,action) {
                try { if(!fence())throw new Error('Resource Storage Ownership Changed'); action(); }
                catch(error) { fail(tx,error); }
            }
            function fail(tx,error) {
                tx.resyncFailure=String(error.message || error);
                try { tx.abort(); } catch(ignored) {}
            }
            return {
                abort:function() { active.forEach(function(tx) { try { tx.abort(); } catch(ignored) {} }); },
                load:function(fence,completion) {
                    run(fence,completion,function(tx,output,cleanup) {
                        var store=tx.objectStore('values'), journal='mutation-recovery.v1', body='mutation-body.v1.';
                        var marker=store.get(prefix+'initialized.v1');
                        marker.onsuccess=function() { checked(tx,fence,function() {
                            ['payload',journal].forEach(function(key) {
                                var request=store.get(prefix+key);
                                request.onsuccess=function() { checked(tx,fence,function() {
                                    var value=request.result;
                                    if(value===undefined && !marker.result) {
                                        try { value=window.localStorage.getItem(prefix+key); }
                                        catch(error) { if(key!== 'payload')throw error; store.delete(prefix+key); return; }
                                        if(value!==null)cleanup.push([key,value]);
                                    }
                                    if(key==='payload' && value!=null && (typeof value!=='string'||value.length>33554432)) {
                                        store.delete(prefix+key);
                                        return;
                                    }
                                    if(value!=null && typeof value!=='string')throw new Error('Resource Recovery Storage Is Invalid');
                                    if(value!=null && value.length>16777216 && key===journal)throw new Error('Resource Recovery Storage Is Too Large');
                                    if(request.result===undefined && value!=null)store.put(value,prefix+key);
                                    if(value!=null)output[key]=value;
                                    if(key===journal) {
                                        var total=value==null?0:value.length;
                                        if(value) {
                                            var index=JSON.parse(value);
                                            if(!Array.isArray(index.mutations)||index.mutations.length>256)throw new Error('Resource Recovery Storage Is Invalid');
                                            if(index.version===3)index.mutations.forEach(function(entry) {
                                                if(entry.envelopeRef==null)return;
                                                if(entry.envelopeRef!==body+entry.mutationId || !/^[0-9a-f-]{36}$/.test(entry.mutationId))throw new Error('Resource Recovery Storage Is Invalid');
                                                var original=store.get(prefix+entry.envelopeRef);
                                                original.onsuccess=function() { checked(tx,fence,function() {
                                                    var content=original.result;
                                                    if(typeof content!=='string'||content.length>1048576)throw new Error('Retained Mutation Request Is Invalid');
                                                    total+=content.length;
                                                    if(total>16777216)throw new Error('Resource Recovery Storage Is Too Large');
                                                    output[entry.envelopeRef]=content;
                                                }); };
                                            });
                                        }
                                    }
                                }); };
                            });
                            store.put('1',prefix+'initialized.v1');
                        }); };
                    });
                },
                commit:function(changes,retained,fence,completion) {
                    run(fence,completion,function(tx,output) {
                        var store=tx.objectStore('values');
                        Object.keys(changes).forEach(function(key) {
                            if(changes[key]==null)store.delete(prefix+key);
                            else store.put(changes[key],prefix+key);
                        });
                        if(retained) {
                            var body=prefix+'mutation-body.v1.', range=IDBKeyRange.bound(body,body+'\uffff');
                            var cursor=store.openKeyCursor(range), scanned=0;
                            cursor.onsuccess=function() { checked(tx,fence,function() {
                                var row=cursor.result;
                                if(!row)return;
                                if(!retained[row.key]) {
                                    store.delete(row.key);
                                    output[row.key.substring(prefix.length)]=null;
                                }
                                if(++scanned<512)row.continue();
                            }); };
                        }
                    });
                }
            };
            """)
    private static native Database database(String prefix);
}
