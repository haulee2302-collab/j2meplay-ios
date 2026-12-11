package com.j2meplay.aot;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import com.j2meplay.aot.ClassFileParser.FieldData;

/** Mutable class state, owned by one guest runtime. */
final class ClassState {
    int initialization;
    final Map<FieldData, Object> staticValues =
            Collections.synchronizedMap(new HashMap<FieldData, Object>());
}
