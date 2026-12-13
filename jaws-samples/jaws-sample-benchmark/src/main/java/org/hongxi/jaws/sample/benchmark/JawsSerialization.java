package org.hongxi.jaws.sample.benchmark;

import com.alibaba.fastjson2.JSONB;
import com.alibaba.fastjson2.JSONReader;
import com.alibaba.fastjson2.JSONWriter;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.serialize.ObjectInput;
import org.apache.dubbo.common.serialize.ObjectOutput;
import org.apache.dubbo.common.serialize.Serialization;
import org.apache.dubbo.common.serialize.fastjson2.Fastjson2CreatorManager;
import org.apache.dubbo.common.serialize.fastjson2.Fastjson2SecurityManager;
import org.apache.dubbo.common.utils.ClassUtils;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Runs the dubbo protocol on a serialization that encodes the fixed protocol fields natively,
 * registered as the {@code jaws} extension of dubbo's {@code serialization} SPI so a benchmark
 * can select it with {@code -Dserialization=jaws}.
 *
 * <p>dubbo's own {@code FastJson2ObjectOutput} routes every {@code writeUTF} / {@code writeByte}
 * / {@code writeInt} call through {@code writeObject}, so the protocol metadata (path, version,
 * method name, parameter descriptor, attachments) each pays a JSONB round trip on both the
 * encoding and the decoding side. This implementation keeps the object payload on JSONB and
 * writes the fixed fields straight to the stream, which isolates that cost.
 *
 * <p>The content type id is 30: the dubbo protocol keeps only five bits for it
 * ({@code SERIALIZATION_MASK = 0x1f}), and dubbo already claims
 * 2/3/4/6/7/8/9/10/11/12/16/18/21/22/23/25/27/28/31. Reusing 23 would collide with the built-in
 * fastjson2 extension, and {@code CodecSupport} silently drops the later one of a colliding pair.
 *
 * <p>Both peers must run this class: the wire format of the metadata fields differs from the
 * built-in fastjson2 one, so mixing it with a stock dubbo peer fails to decode.
 */
public class JawsSerialization implements Serialization {

    private static final byte SERIALIZATION_ID = 30;

    private static final String CONTENT_TYPE = "text/jsonb";

    @Override
    public byte getContentTypeId() {
        return SERIALIZATION_ID;
    }

    @Override
    public String getContentType() {
        return CONTENT_TYPE;
    }

    @Override
    public ObjectOutput serialize(URL url, OutputStream output) throws IOException {
        return new NativeObjectOutput(creatorManager(url), securityManager(url), output);
    }

    @Override
    public ObjectInput deserialize(URL url, InputStream input) throws IOException {
        return new NativeObjectInput(creatorManager(url), securityManager(url), input);
    }

    private static Fastjson2CreatorManager creatorManager(URL url) {
        return frameworkModel(url).getBeanFactory().getBean(Fastjson2CreatorManager.class);
    }

    private static Fastjson2SecurityManager securityManager(URL url) {
        return frameworkModel(url).getBeanFactory().getBean(Fastjson2SecurityManager.class);
    }

    private static FrameworkModel frameworkModel(URL url) {
        return Optional.ofNullable(url).map(URL::getOrDefaultFrameworkModel).orElseGet(FrameworkModel::defaultModel);
    }

    private static final class NativeObjectOutput implements ObjectOutput {

        private final Fastjson2CreatorManager creatorManager;
        private final Fastjson2SecurityManager securityManager;
        private final DataOutputStream out;
        private volatile ClassLoader classLoader;

        NativeObjectOutput(
                Fastjson2CreatorManager creatorManager, Fastjson2SecurityManager securityManager, OutputStream output) {
            this.creatorManager = creatorManager;
            this.securityManager = securityManager;
            this.classLoader = Thread.currentThread().getContextClassLoader();
            this.out = new DataOutputStream(output);
            creatorManager.setCreator(classLoader);
        }

        @Override
        public void writeBool(boolean v) throws IOException {
            out.writeBoolean(v);
        }

        @Override
        public void writeByte(byte v) throws IOException {
            out.writeByte(v);
        }

        @Override
        public void writeShort(short v) throws IOException {
            out.writeShort(v);
        }

        @Override
        public void writeInt(int v) throws IOException {
            out.writeInt(v);
        }

        @Override
        public void writeLong(long v) throws IOException {
            out.writeLong(v);
        }

        @Override
        public void writeFloat(float v) throws IOException {
            out.writeFloat(v);
        }

        @Override
        public void writeDouble(double v) throws IOException {
            out.writeDouble(v);
        }

        @Override
        public void writeUTF(String v) throws IOException {
            if (v == null) {
                out.writeInt(-1);
                return;
            }
            byte[] bytes = v.getBytes(StandardCharsets.UTF_8);
            out.writeInt(bytes.length);
            out.write(bytes);
        }

        @Override
        public void writeBytes(byte[] v) throws IOException {
            out.writeInt(v.length);
            out.write(v);
        }

        @Override
        public void writeBytes(byte[] v, int off, int len) throws IOException {
            out.writeInt(len);
            out.write(v, off, len);
        }

        @Override
        public void writeObject(Object obj) throws IOException {
            updateClassLoaderIfNeed();
            byte[] bytes;
            if (securityManager.getSecurityFilter().isCheckSerializable()) {
                bytes = JSONB.toBytes(
                        obj,
                        JSONWriter.Feature.WriteClassName,
                        JSONWriter.Feature.FieldBased,
                        JSONWriter.Feature.ErrorOnNoneSerializable,
                        JSONWriter.Feature.ReferenceDetection,
                        JSONWriter.Feature.WriteNulls,
                        JSONWriter.Feature.NotWriteDefaultValue,
                        JSONWriter.Feature.NotWriteHashMapArrayListClassName,
                        JSONWriter.Feature.WriteNameAsSymbol);
            } else {
                bytes = JSONB.toBytes(
                        obj,
                        JSONWriter.Feature.WriteClassName,
                        JSONWriter.Feature.FieldBased,
                        JSONWriter.Feature.ReferenceDetection,
                        JSONWriter.Feature.WriteNulls,
                        JSONWriter.Feature.NotWriteDefaultValue,
                        JSONWriter.Feature.NotWriteHashMapArrayListClassName,
                        JSONWriter.Feature.WriteNameAsSymbol);
            }
            out.writeInt(bytes.length);
            out.write(bytes);
            out.flush();
        }

        @Override
        public void flushBuffer() throws IOException {
            out.flush();
        }

        private void updateClassLoaderIfNeed() {
            ClassLoader currentClassLoader = Thread.currentThread().getContextClassLoader();
            if (currentClassLoader != classLoader) {
                creatorManager.setCreator(currentClassLoader);
                classLoader = currentClassLoader;
            }
        }
    }

    private static final class NativeObjectInput implements ObjectInput {

        private final Fastjson2CreatorManager creatorManager;
        private final Fastjson2SecurityManager securityManager;
        private final DataInputStream in;
        private volatile ClassLoader classLoader;

        NativeObjectInput(
                Fastjson2CreatorManager creatorManager, Fastjson2SecurityManager securityManager, InputStream input) {
            this.creatorManager = creatorManager;
            this.securityManager = securityManager;
            this.classLoader = Thread.currentThread().getContextClassLoader();
            this.in = new DataInputStream(input);
            creatorManager.setCreator(classLoader);
        }

        @Override
        public boolean readBool() throws IOException {
            return in.readBoolean();
        }

        @Override
        public byte readByte() throws IOException {
            return in.readByte();
        }

        @Override
        public short readShort() throws IOException {
            return in.readShort();
        }

        @Override
        public int readInt() throws IOException {
            return in.readInt();
        }

        @Override
        public long readLong() throws IOException {
            return in.readLong();
        }

        @Override
        public float readFloat() throws IOException {
            return in.readFloat();
        }

        @Override
        public double readDouble() throws IOException {
            return in.readDouble();
        }

        @Override
        public String readUTF() throws IOException {
            int length = in.readInt();
            if (length < 0) {
                return null;
            }
            byte[] bytes = new byte[length];
            in.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }

        @Override
        public byte[] readBytes() throws IOException {
            int length = in.readInt();
            byte[] bytes = new byte[length];
            in.readFully(bytes);
            return bytes;
        }

        @Override
        public Object readObject() throws IOException, ClassNotFoundException {
            return readObject(Object.class);
        }

        @Override
        public <T> T readObject(Class<T> cls) throws IOException {
            updateClassLoaderIfNeed();
            byte[] bytes = readPayload();
            Fastjson2SecurityManager.Handler securityFilter = securityManager.getSecurityFilter();
            T result;
            if (securityFilter.isCheckSerializable()) {
                result = JSONB.parseObject(
                        bytes,
                        cls,
                        securityFilter,
                        JSONReader.Feature.UseDefaultConstructorAsPossible,
                        JSONReader.Feature.ErrorOnNoneSerializable,
                        JSONReader.Feature.IgnoreAutoTypeNotMatch,
                        JSONReader.Feature.UseNativeObject,
                        JSONReader.Feature.FieldBased);
            } else {
                result = JSONB.parseObject(
                        bytes,
                        cls,
                        securityFilter,
                        JSONReader.Feature.UseDefaultConstructorAsPossible,
                        JSONReader.Feature.UseNativeObject,
                        JSONReader.Feature.IgnoreAutoTypeNotMatch,
                        JSONReader.Feature.FieldBased);
            }
            if (result != null && cls != null && !ClassUtils.isMatch(result.getClass(), cls)) {
                throw new IllegalArgumentException(
                        "deserialize failed. expected class: " + cls + " but actual class: " + result.getClass());
            }
            return result;
        }

        @Override
        public <T> T readObject(Class<T> cls, Type type) throws IOException {
            return readObject(cls);
        }

        private byte[] readPayload() throws IOException {
            int length = in.readInt();
            byte[] bytes = new byte[length];
            in.readFully(bytes);
            return bytes;
        }

        private void updateClassLoaderIfNeed() {
            ClassLoader currentClassLoader = Thread.currentThread().getContextClassLoader();
            if (currentClassLoader != classLoader) {
                creatorManager.setCreator(currentClassLoader);
                classLoader = currentClassLoader;
            }
        }
    }
}
