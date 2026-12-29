package dev.emortal.tnt.core.format;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The strings and compound shapes used by a world, filled while writing */
public final class NbtTables {
    private final Map<String, Integer> stringIds = new HashMap<>();
    public final List<String> strings = new ArrayList<>();
    private final Map<NbtShape, Integer> shapeIds = new HashMap<>();
    public final List<NbtShape> shapes = new ArrayList<>();

    public void seedExisting(String[] existingStrings, NbtShape[] existingShapes) {
        for (String s : existingStrings) string(s);
        for (NbtShape shape : existingShapes) shape(shape);
    }

    public int string(String value) {
        Integer id = stringIds.putIfAbsent(value, strings.size());
        if (id != null) return id;
        strings.add(value);
        return strings.size() - 1;
    }

    public int shape(NbtShape shape) {
        Integer id = shapeIds.putIfAbsent(shape, shapes.size());
        if (id != null) return id;
        for (String name : shape.names()) string(name);
        shapes.add(shape);
        return shapes.size() - 1;
    }
}
