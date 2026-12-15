package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.guicedinjection.representations.GlueList;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serial;
import java.io.Serializable;
import java.util.Arrays;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.NoSuchElementException;
import org.junit.jupiter.api.Test;

class GlueListTest {
    @Test
    void growsAcrossNodesAndPreservesOrderAfterIndexedChanges() {
        var values = new GlueList<String>(2);
        assertTrue(values.isEmpty());
        assertTrue(values.addAll(List.of("a", "c")));
        assertTrue(values.addAll(List.of("d", "e", "f")));
        values.add(1, "b");
        values.add(values.size(), "g");
        assertEquals("d", values.set(3, "D"));
        assertEquals("a", values.removeFirst());
        assertEquals("g", values.removeLast());
        assertEquals(List.of("b", "c", "D", "e", "f"), values);
        assertEquals(List.of("c", "D", "e"), values.subList(1, 4));
        assertArrayEquals(new String[]{"b", "c", "D", "e", "f"}, values.toArray(String[]::new));
    }

    @Test
    void bulkAppendsUseRemainingCapacityAndAllocateOnlyAsNeeded() {
        var values = new GlueList<Integer>(4);
        assertTrue(values.add(0));
        assertTrue(values.addAll(List.of(1, 2)));
        assertTrue(values.addAll(List.of(3, 4, 5)));
        assertFalse(values.addAll(List.of()));
        assertEquals(List.of(0, 1, 2, 3, 4, 5), values);
        assertThrows(NullPointerException.class, () -> values.addAll(null));
    }

    @Test
    void findsDuplicatesAndNullsAcrossNodeBoundaries() {
        var values = new GlueList<String>(Arrays.asList(null, "match"));
        values.addAll(Arrays.asList("other", "match", null));

        assertEquals(0, values.indexOf(null));
        assertEquals(4, values.lastIndexOf(null));
        assertEquals(1, values.indexOf("match"));
        assertEquals(3, values.lastIndexOf("match"));
        assertEquals(-1, values.lastIndexOf("missing"));
        assertFalse(values.contains("missing"));
        assertFalse(values.remove("missing"));
        assertTrue(values.removeAll(Arrays.asList(null, "other")));
        assertFalse(values.removeAll(List.of()));
        assertTrue(values.retainAll(Arrays.asList("match")));
        assertEquals(List.of("match", "match"), values);
        assertFalse(values.retainAll(List.of("match")));
    }

    @Test
    void rejectsOutOfRangeAccessAndInsertion() {
        var values = new GlueList<>(List.of("first"));
        assertThrows(IndexOutOfBoundsException.class, () -> values.get(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> values.get(values.size()));
        assertThrows(IndexOutOfBoundsException.class, () -> values.add(-1, "invalid"));
        assertThrows(IndexOutOfBoundsException.class, () -> values.add(values.size() + 1, "invalid"));
        assertThrows(IndexOutOfBoundsException.class, () -> values.listIterator(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> values.listIterator(values.size() + 1));
        assertEquals(List.of("first"), values);
    }

    @Test
    void iteratorTravelsBackAcrossNodesAndRejectsConcurrentChanges() {
        var values = new GlueList<>(List.of("a", "b"));
        values.addAll(List.of("c", "d"));
        var reverse = values.listIterator(values.size());
        assertFalse(reverse.hasNext());
        assertThrows(NoSuchElementException.class, reverse::next);
        assertThrows(IllegalStateException.class, reverse::remove);
        assertThrows(IllegalStateException.class, () -> reverse.set("invalid"));
        for (String expected : List.of("d", "c", "b", "a")) {
            assertTrue(reverse.hasPrevious());
            assertEquals(expected, reverse.previous());
        }
        assertFalse(reverse.hasPrevious());
        assertEquals(0, reverse.nextIndex());
        assertEquals(-1, reverse.previousIndex());
        assertThrows(NoSuchElementException.class, reverse::previous);

        var forward = values.listIterator();
        assertEquals("a", forward.next());
        forward.set("A");
        forward.add("inserted");
        assertEquals("b", forward.next());
        forward.remove();
        assertEquals(List.of("A", "inserted", "c", "d"), values);
        values.add("e");
        assertThrows(ConcurrentModificationException.class, forward::next);
    }

    @Test
    void cloningAndSerializationKeepOrderAfterStorageIsCleared() throws Exception {
        var values = new GlueList<String>(1);
        values.add("first");
        values.add(null);
        values.add("last");
        values.trimToSize();

        var bytes = new ByteArrayOutputStream();
        try (var output = new ObjectOutputStream(bytes)) {
            output.writeObject(values);
        }
        var clone = assertInstanceOf(GlueList.class, values.clone());
        values.clear();
        assertTrue(values.isEmpty());
        assertArrayEquals(new Object[0], values.toArray());
        assertEquals(Arrays.asList("first", null, "last"), clone);
        try (var input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertEquals(clone, input.readObject());
        }

        values.trimToSize();
        values.add("reused");
        assertEquals(List.of("reused"), values);
    }

    @Test
    void serializationRestoresListThatHasOutgrownItsInitialNode() throws Exception {
        var values = new GlueList<Integer>(2);
        for (int i = 0; i < 30; i++) values.add(i);

        var bytes = new ByteArrayOutputStream();
        try (var output = new ObjectOutputStream(bytes)) {
            output.writeObject(values);
        }
        try (var input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertEquals(values, input.readObject());
        }
    }

    @Test
    void cloningPreservesSubclassAndOnlyCopiesListStorage() {
        class TaggedList extends GlueList<StringBuilder> {
            final Object tag = new Object();
        }
        var values = new TaggedList();
        var element = new StringBuilder("shared");
        values.add(element);

        var clone = assertInstanceOf(TaggedList.class, values.clone());
        assertSame(values.tag, clone.tag);
        assertSame(element, clone.getFirst());
        clone.clear();
        assertEquals(1, values.size());
    }

    @Test
    void serializationDetectsMutationByItsLastElement() throws Exception {
        var values = new GlueList<Object>();
        values.add(new MutatingElement(values));
        try (var output = new ObjectOutputStream(new ByteArrayOutputStream())) {
            assertThrows(ConcurrentModificationException.class, () -> output.writeObject(values));
        }
    }

    @Test
    void typedArrayReusesOversizedDestinationAndSetsTerminator() {
        var values = new GlueList<>(List.of("left", "right"));
        String[] storage = {"old", "old", "old", "keep"};

        assertSame(storage, values.toArray(storage));
        assertArrayEquals(new String[]{"left", "right", null, "keep"}, storage);
        assertArrayEquals(new String[]{"left", "right"}, values.toArray(new String[0]));
    }

    @Test
    void inheritsListEqualityAndHashingAcrossDifferentStorageLayouts() {
        var values = new GlueList<String>(2);
        List<String> expected = List.of("first", "second", "third");
        expected.forEach(values::add);

        assertEquals(expected, values);
        assertEquals(values, expected);
        assertEquals(expected.hashCode(), values.hashCode());
    }

    private record MutatingElement(GlueList<Object> owner) implements Serializable {
        @Serial
        private Object writeReplace() {
            owner.clear();
            return "replaced";
        }
    }
}
