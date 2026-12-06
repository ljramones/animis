package org.dynamisengine.animis.loader;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class SparseAnimationTest {
  @Test
  void sparseTranslationKeyUsesTheAccessorOverride() throws Exception {
    var data = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
    data.putFloat(0).putFloat(1).putInt(1).putFloat(2).putFloat(3).putFloat(4);
    var json = """
        {"asset":{"version":"2.0"},"nodes":[{}],"skins":[{"joints":[0]}],
         "buffers":[{"uri":"data:application/octet-stream;base64,%s","byteLength":24}],
         "bufferViews":[{"buffer":0,"byteLength":8},{"buffer":0,"byteOffset":8,"byteLength":1},
                        {"buffer":0,"byteOffset":12,"byteLength":12}],
         "accessors":[{"bufferView":0,"componentType":5126,"count":2,"type":"SCALAR"},
                      {"componentType":5126,"count":2,"type":"VEC3","sparse":{"count":1,
                       "indices":{"bufferView":1,"componentType":5121},"values":{"bufferView":2}}}],
         "animations":[{"samplers":[{"input":0,"output":1}],"channels":[
                      {"sampler":0,"target":{"node":0,"path":"translation"}}]}]}
        """.formatted(Base64.getEncoder().encodeToString(data.array()));
    var result = new GltfAnimationLoader().load(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), "gltf");
    assertArrayEquals(new float[] {0, 0, 0, 2, 3, 4}, result.clips().getFirst().tracks().getFirst().translations());
  }
}
