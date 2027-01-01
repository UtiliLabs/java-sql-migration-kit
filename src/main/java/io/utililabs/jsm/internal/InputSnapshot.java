package io.utililabs.jsm.internal;

import java.util.*;

/** Defensive copies for caller-owned configuration. Never allocate from an untrusted count. */
public final class InputSnapshot {
    private InputSnapshot() {}

    /** Reject isolated UTF-16 units before UTF-8 serialization can replace them. */
    public static boolean validSetting(String value) {
        if (value==null) return false;
        for (int i=0;i<value.length();i++) {
            char c=value.charAt(i);
            if (Character.isISOControl(c)) return false;
            if (Character.isSurrogate(c) && (++i>=value.length() || !Character.isSurrogatePair(c,value.charAt(i))))
                return false;
        }
        return true;
    }

    /** Validation failures with product-authored messages safe for display.
     * Never include exception messages, paths, SQL or caller-supplied values. */
    public static final class InvalidInput extends IllegalArgumentException {
        private static final long serialVersionUID=1L;
        public InvalidInput(String reason) { super(reason); }
    }

    // Collection.size() saturates at Integer.MAX_VALUE. Such a count is
    // not exact and cannot be represented by the backing array of a snapshot.
    private static final int MAX_ARRAY_SIZE=Integer.MAX_VALUE-8;

    public static void visit(Collection<?> source,int limit,String issue,java.util.function.Consumer<Object> sink) {
        visit(source,limit,issue,issue,sink);
    }

    public static void visit(Collection<?> source,int limit,String issue,String excess,
                             java.util.function.Consumer<Object> sink) {
        if (source==null) throw new InvalidInput(issue);
        int size=read(source::size,issue);
        if (size>limit) throw new InvalidInput(excess);
        if (size<0 || size>MAX_ARRAY_SIZE) throw new InvalidInput(issue);
        Iterator<?> entries=read(source::iterator,issue);
        if (entries==null) throw new InvalidInput(issue);
        int seen=0;
        while (true) {
            Object value;
            try {
                if (!entries.hasNext()) break;
                if (seen>=size) throw new InvalidInput(issue);
                value=entries.next();
            } catch (RuntimeException invalid) {
                throw new InvalidInput(issue);
            }
            seen++;
            // Internal validation must retain its own reason and stack.
            sink.accept(value);
        }
        if (seen!=size || size!=read(source::size,issue)) throw new InvalidInput(issue);
    }

    // Calls into caller-owned containers can fail with arbitrary messages.
    // Do not propagate those messages or classify engine exceptions as input.
    private static <T> T read(java.util.function.Supplier<T> accessor,String issue) {
        try { return accessor.get(); }
        catch (RuntimeException invalid) { throw new InvalidInput(issue); }
    }

    /** Freeze an engine-owned list without retaining its backing document. */
    public static <T> List<T> freeze(List<T> values) {
        switch (values.size()) {
            case 0: return Collections.emptyList();
            case 1: return Collections.singletonList(values.get(0));
            default: return Collections.unmodifiableList(new ArrayList<>(values));
        }
    }

    public static <T> List<T> list(Collection<?> source,Class<T> type,String issue) {
        return list(source,type,MAX_ARRAY_SIZE,issue,issue);
    }

    public static <T> List<T> list(Collection<?> source,Class<T> type,int limit,String issue,String excess) {
        List<T> copy=new ArrayList<>();
        visit(source,limit,issue,excess,value->{
            if (!type.isInstance(value)) throw new InvalidInput(issue);
            copy.add(type.cast(value));
        });
        return copy;
    }

    public static void fields(Map<?,?> source,int limit,String issue,java.util.function.BiConsumer<Object,Object> sink) {
        fields(source,limit,issue,issue,sink);
    }

    private static void fields(Map<?,?> source,int limit,String issue,String excess,java.util.function.BiConsumer<Object,Object> sink) {
        if (source==null) throw new InvalidInput(issue);
        int count=read(source::size,issue);
        if (count>limit) throw new InvalidInput(excess);
        if (count<0 || count>MAX_ARRAY_SIZE) throw new InvalidInput(issue);
        Set<?> set=read(source::entrySet,issue);
        if (set==null || read(set::size,issue)!=count) throw new InvalidInput(issue);
        int[] visited={0};
        visit(set,count,issue,item->{
            visited[0]++;
            if (!(item instanceof Map.Entry<?,?>)) throw new InvalidInput(issue);
            Map.Entry<?,?> entry=(Map.Entry<?,?>)item;
            sink.accept(read(entry::getKey,issue),read(entry::getValue,issue));
        });
        if (visited[0]!=count || count!=read(source::size,issue)) throw new InvalidInput(issue);
    }

    public static <K,V> Map<K,V> map(Map<?,?> source,Class<K> keys,Class<V> values,int limit,String issue) {
        return map(source,keys,values,limit,issue,issue);
    }

    public static <K,V> Map<K,V> map(Map<?,?> source,Class<K> keys,Class<V> values,int limit,String issue,String excess) {
        Map<K,V> copy=new LinkedHashMap<>();
        fields(source,limit,issue,excess,(key,value)->{
            if (!keys.isInstance(key) || !values.isInstance(value) ||
                    copy.put(keys.cast(key),values.cast(value))!=null) throw new InvalidInput(issue);
        });
        return copy;
    }
}
