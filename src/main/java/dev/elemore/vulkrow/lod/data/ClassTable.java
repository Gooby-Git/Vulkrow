// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Vulkrow authors. Originally Vista, by the same author.

package dev.elemore.vulkrow.lod.data;

@FunctionalInterface
public interface ClassTable {
    /** {@link BlockClass} of a block-state id. Unknown ids must answer {@link BlockClass#SOLID}. */
    int classOf(int block);
}
