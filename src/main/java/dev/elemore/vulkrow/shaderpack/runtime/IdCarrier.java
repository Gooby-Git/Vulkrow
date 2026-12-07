package dev.elemore.vulkrow.shaderpack.runtime;

/** implemented by BufferBuilder and MeshData (mixins): the buffer's IdRecord, null = none recorded */
public interface IdCarrier {
    IdRecord vulkrow$ids();

    void vulkrow$setIds(IdRecord r);
}
