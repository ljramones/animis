package org.dynamisengine.animis.loader;

import org.dynamisengine.animis.clip.Clip;
import org.dynamisengine.animis.clip.ClipId;
import org.dynamisengine.animis.clip.CurveTypeHint;
import org.dynamisengine.animis.clip.TrackMetadata;
import org.dynamisengine.animis.clip.TransformTrack;
import org.dynamisengine.animis.skeleton.BindTransform;
import org.dynamisengine.animis.skeleton.Joint;
import org.dynamisengine.animis.skeleton.Skeleton;
import org.dynamisengine.vectrix.core.Matrix4f;
import org.dynamisengine.vectrix.core.Quaternionf;
import org.dynamisengine.vectrix.core.Vector3f;
import org.dynamisengine.gltf.GltfReader;
import org.dynamisengine.gltf.GltfDocument;
import org.dynamisengine.gltf.GltfAccessor;
import org.dynamisengine.gltf.GltfLimits;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class GltfAnimationLoader implements AnimationLoader {
  private static final float DEFAULT_INTERVAL = 1.0f / 30.0f;
  @Override
  public AnimationLoadResult load(final Path path) throws IOException {
    if (path == null) throw new IllegalArgumentException("path must be non-null");
    return loadDocument(GltfReader.read(path));
  }

  @Override
  public AnimationLoadResult load(final InputStream stream, final String formatHint) throws IOException {
    if (stream == null) throw new IllegalArgumentException("stream must be non-null");
    boolean binary = formatHint != null && formatHint.toLowerCase(java.util.Locale.ROOT).contains("glb");
    return loadDocument(GltfReader.read(stream, null, GltfLimits.DEFAULT, binary));
  }

  private AnimationLoadResult loadDocument(final GltfDocument document) {
    final var nodes = document.nodes();
    final var skins = document.skins();
    final var animations = document.animations();
    final var accessors = document.accessors();
    final Map<Integer, Integer> parentNodeMap = buildParentNodeMap(nodes);

    if (skins.isEmpty()) {
      throw new IllegalArgumentException("Missing skins[]; animation skeleton cannot be built");
    }

    final ArrayList<SkinContext> skinContexts = new ArrayList<>();
    final Set<Integer> allJointNodes = new HashSet<>();
    for (int skinIndex = 0; skinIndex < skins.size(); skinIndex++) {
      final SkinContext context = buildSkinContext(skinIndex, skins.get(skinIndex), nodes, parentNodeMap, accessors);
      skinContexts.add(context);
      allJointNodes.addAll(context.nodeToJoint.keySet());
    }

    validateChannelTargets(animations, allJointNodes);

    final ArrayList<Clip> clips = new ArrayList<>();
    final HashMap<Integer, Integer> clipToSkeleton = new HashMap<>();
    for (int animIndex = 0; animIndex < animations.size(); animIndex++) {
      final var animation = animations.get(animIndex);
      final String baseName = animation.name() == null ? "animation_" + animIndex : animation.name();
      for (int skinIndex = 0; skinIndex < skinContexts.size(); skinIndex++) {
        final SkinContext skin = skinContexts.get(skinIndex);
        final Clip clip = buildClipForSkin(
            animation, baseName, skin, accessors, animIndex, skinIndex);
        if (clip == null) {
          continue;
        }
        final int clipIndex = clips.size();
        clips.add(clip);
        clipToSkeleton.put(clipIndex, skinIndex);
      }
    }

    final List<Skeleton> skeletons = skinContexts.stream().map(ctx -> ctx.skeleton).toList();
    return new AnimationLoadResult(skeletons, clips, clipToSkeleton);
  }

  private static SkinContext buildSkinContext(
      final int skinIndex,
      final GltfDocument.Skin skin,
      final List<GltfDocument.Node> nodes,
      final Map<Integer, Integer> parentNodeMap,
      final List<GltfAccessor> accessors) {
    final var skinJoints = skin.joints();
    if (skinJoints.isEmpty()) {
      throw new IllegalArgumentException("skin[" + skinIndex + "] joints is empty");
    }

    final HashMap<Integer, Integer> nodeToJoint = new HashMap<>();
    final ArrayList<Integer> jointNodes = new ArrayList<>(skinJoints.size());
    for (int i = 0; i < skinJoints.size(); i++) {
      final int nodeIndex = skinJoints.get(i);
      nodeToJoint.put(nodeIndex, i);
      jointNodes.add(nodeIndex);
    }

    final float[] inverseBind = readInverseBindMatrices(skin, accessors, jointNodes.size());
    final Matrix4f[] worldBind = inverseBind == null ? null : invertAllMat4(inverseBind, jointNodes.size());

    final ArrayList<Joint> joints = new ArrayList<>(jointNodes.size());
    final Matrix4f tempInv = new Matrix4f();
    final Matrix4f tempLocal = new Matrix4f();
    for (int i = 0; i < jointNodes.size(); i++) {
      final int nodeIndex = jointNodes.get(i);
      final int parentNode = parentNodeMap.getOrDefault(nodeIndex, -1);
      final int parentJoint = parentNode < 0 ? -1 : nodeToJoint.getOrDefault(parentNode, -1);

      final BindTransform bind;
      if (worldBind != null) {
        if (parentJoint < 0) {
          bind = decomposeBind(worldBind[i]);
        } else {
          worldBind[parentJoint].invert(tempInv);
          tempInv.mul(worldBind[i], tempLocal);
          bind = decomposeBind(tempLocal);
        }
      } else {
        bind = bindFromNode(nodes.get(nodeIndex));
      }
      final String name = nodes.get(nodeIndex).name() == null ? "joint_" + i : nodes.get(nodeIndex).name();
      joints.add(new Joint(i, name, parentJoint, bind));
    }

    int rootJoint = 0;
    for (int i = 0; i < joints.size(); i++) {
      if (joints.get(i).parentIndex() < 0) {
        rootJoint = i;
        break;
      }
    }
    return new SkinContext(new Skeleton("skin_" + skinIndex, joints, rootJoint), nodeToJoint);
  }

  private static BindTransform decomposeBind(final Matrix4f m) {
    final Vector3f translation = new Vector3f();
    final Vector3f scale = new Vector3f();
    final Quaternionf rotation = new Quaternionf();
    m.getTranslation(translation);
    m.getScale(scale);
    m.getNormalizedRotation(rotation);
    return new BindTransform(
        translation.x, translation.y, translation.z,
        rotation.x, rotation.y, rotation.z, rotation.w,
        scale.x, scale.y, scale.z);
  }

  private static Clip buildClipForSkin(
      final GltfDocument.Animation animation,
      final String baseName,
      final SkinContext skin,
      final List<GltfAccessor> accessors,
      final int animIndex,
      final int skinIndex) {
    final var channels = animation.channels();
    final var samplers = animation.samplers();
    if (channels.isEmpty() || samplers.isEmpty()) {
      return null;
    }

    final ArrayList<ChannelSample> samples = new ArrayList<>();
    float duration = 0f;
    float minInterval = Float.MAX_VALUE;
    for (int c = 0; c < channels.size(); c++) {
      final var channel = channels.get(c);
      final int nodeIndex = channel.node();
      final Integer jointIndex = skin.nodeToJoint.get(nodeIndex);
      if (jointIndex == null) {
        continue;
      }
      final String path = channel.path();
      if (!path.equals("translation") && !path.equals("rotation") && !path.equals("scale")) {
        continue;
      }

      final int samplerIndex = channel.sampler();
      final var sampler = samplers.get(samplerIndex);
      final String interpolation = sampler.interpolation();
      final int inputAccessor = sampler.input();
      final int outputAccessor = sampler.output();
      final var input = accessors.get(inputAccessor);
      final var output = accessors.get(outputAccessor);
      if (input.components() != 1) {
        throw new IllegalArgumentException("Sampler input accessor must be SCALAR");
      }
      final int expectedComponents = path.equals("rotation") ? 4 : 3;
      if (output.components() != expectedComponents) {
        throw new IllegalArgumentException("Accessor component count mismatch for path " + path);
      }
      if (output.count() != input.count()) {
        throw new IllegalArgumentException("Sampler input/output keyframe count mismatch");
      }
      final float[] times = floats(input);
      final float[] values = floats(output);
      if (times.length == 0) {
        continue;
      }
      duration = Math.max(duration, times[times.length - 1]);
      for (int i = 1; i < times.length; i++) {
        final float d = times[i] - times[i - 1];
        if (d > 1e-6f) {
          minInterval = Math.min(minInterval, d);
        }
      }
      samples.add(new ChannelSample(jointIndex, path, interpolation, times, values, expectedComponents));
    }

    if (samples.isEmpty() || duration <= 0f) {
      return null;
    }
    if (minInterval == Float.MAX_VALUE) {
      minInterval = DEFAULT_INTERVAL;
    }
    final int sampleCount = Math.max(2, 1 + (int) Math.floor(duration / minInterval));
    final HashMap<Integer, TrackBuilder> tracks = new HashMap<>();
    for (final Joint joint : skin.skeleton.joints()) {
      tracks.put(joint.index(), TrackBuilder.fromBind(joint, sampleCount));
    }

    for (int s = 0; s < sampleCount; s++) {
      final float time = Math.min(duration, s * minInterval);
      for (final ChannelSample sample : samples) {
        final TrackBuilder track = tracks.get(sample.jointIndex);
        if (track != null) {
          track.apply(sample.path, s, sample.valueAt(time));
        }
      }
    }

    final ArrayList<TransformTrack> out = new ArrayList<>(tracks.size());
    CurveTypeHint hint = CurveTypeHint.SAMPLED;
    for (final ChannelSample sample : samples) {
      if (sample.interpolation.equals("CUBICSPLINE")) {
        hint = CurveTypeHint.HERMITE;
        break;
      }
    }
    final float sourceFps = averageFps(samples);
    for (final TrackBuilder track : tracks.values()) {
      final TrackMetadata metadata = new TrackMetadata(sourceFps, hint, sampleCount, minInterval, null);
      out.add(new TransformTrack(
          track.jointIndex,
          metadata,
          track.translations,
          normalizeQuaternionArray(track.rotations),
          track.scales));
    }

    final String clipName = skinIndex == 0 ? baseName : (baseName + "_skin" + skinIndex);
    return new Clip(new ClipId("anim_" + animIndex + "_skin_" + skinIndex), clipName, duration, out, Optional.empty(), List.of());
  }

  private static float averageFps(final List<ChannelSample> samples) {
    float sum = 0f;
    int count = 0;
    for (final ChannelSample sample : samples) {
      for (int i = 1; i < sample.times.length; i++) {
        final float d = sample.times[i] - sample.times[i - 1];
        if (d > 1e-6f) {
          sum += d;
          count++;
        }
      }
    }
    if (count == 0) {
      return 0f;
    }
    return 1f / (sum / count);
  }

  private static float[] readInverseBindMatrices(
      final GltfDocument.Skin skin,
      final List<GltfAccessor> accessors,
      final int expectedJoints) {
    if (skin.inverseBindMatrices() == null) return null;
    final var acc = accessors.get(skin.inverseBindMatrices());
    if (acc.components() != 16) {
      throw new IllegalArgumentException("inverseBindMatrices accessor must be MAT4");
    }
    if (acc.count() != expectedJoints) {
      throw new IllegalArgumentException("inverseBindMatrices count does not match joint count");
    }
    return floats(acc);
  }

  private static float[] floats(final GltfAccessor accessor) {
    if (accessor.componentType() != 5126) {
      throw new IllegalArgumentException("Animation and inverse bind accessors must use FLOAT components");
    }
    final float[] values = new float[Math.multiplyExact(accessor.count(), accessor.components())];
    int offset = 0;
    for (int element = 0; element < accessor.count(); element++) {
      for (int component = 0; component < accessor.components(); component++) {
        values[offset++] = accessor.getFloat(element, component);
      }
    }
    return values;
  }

  private static Matrix4f[] invertAllMat4(final float[] mats, final int count) {
    final Matrix4f src = new Matrix4f();
    final Matrix4f[] out = new Matrix4f[count];
    for (int i = 0; i < count; i++) {
      final float[] slice = new float[16];
      System.arraycopy(mats, i * 16, slice, 0, 16);
      src.set(slice);
      out[i] = new Matrix4f();
      src.invert(out[i]);
    }
    return out;
  }

  private static Map<Integer, Integer> buildParentNodeMap(final List<GltfDocument.Node> nodes) {
    final HashMap<Integer, Integer> parent = new HashMap<>();
    for (int i = 0; i < nodes.size(); i++) {
      for (final int child : nodes.get(i).children()) {
        parent.put(child, i);
      }
    }
    return parent;
  }

  private static void validateChannelTargets(final List<GltfDocument.Animation> animations, final Set<Integer> jointNodes) {
    for (var animation : animations) {
      for (var channel : animation.channels()) {
        if (!jointNodes.contains(channel.node())) {
          throw new IllegalArgumentException("Animation channel target node is not part of any skin joints: " + channel.node());
        }
      }
    }
  }

  private static BindTransform bindFromNode(final GltfDocument.Node node) {
    final var t = node.translation().isEmpty() ? List.of(0f, 0f, 0f) : node.translation();
    final var r = node.rotation().isEmpty() ? List.of(0f, 0f, 0f, 1f) : node.rotation();
    final var s = node.scale().isEmpty() ? List.of(1f, 1f, 1f) : node.scale();
    final var q = new Quaternionf(r.get(0), r.get(1), r.get(2), r.get(3)).normalize();
    return new BindTransform(t.get(0), t.get(1), t.get(2), q.x, q.y, q.z, q.w, s.get(0), s.get(1), s.get(2));
  }

  private static float[] normalizeQuaternionArray(final float[] q) {
    final Quaternionf temp = new Quaternionf();
    for (int i = 0; i < q.length; i += 4) {
      temp.set(q[i], q[i + 1], q[i + 2], q[i + 3]).normalize();
      q[i] = temp.x;
      q[i + 1] = temp.y;
      q[i + 2] = temp.z;
      q[i + 3] = temp.w;
    }
    return q;
  }

  private record SkinContext(Skeleton skeleton, Map<Integer, Integer> nodeToJoint) {}

  private static final class ChannelSample {
    private final int jointIndex;
    private final String path;
    private final String interpolation;
    private final float[] times;
    private final float[] values;
    private final int components;

    private ChannelSample(
        final int jointIndex,
        final String path,
        final String interpolation,
        final float[] times,
        final float[] values,
        final int components) {
      this.jointIndex = jointIndex;
      this.path = path;
      this.interpolation = interpolation;
      this.times = times;
      this.values = values;
      this.components = components;
    }

    private float[] valueAt(final float time) {
      if (this.times.length == 1 || time <= this.times[0]) {
        return key(0);
      }
      final int last = this.times.length - 1;
      if (time >= this.times[last]) {
        return key(last);
      }
      int right = 1;
      while (right < this.times.length && this.times[right] < time) {
        right++;
      }
      final int left = right - 1;
      final float t0 = this.times[left];
      final float t1 = this.times[right];
      final float alpha = (time - t0) / Math.max(1e-6f, t1 - t0);
      final float[] a = key(left);
      if (this.interpolation.equals("STEP")) {
        return a;
      }
      final float[] b = key(right);
      if (this.path.equals("rotation")) {
        return slerpArray(a, b, alpha);
      }
      return lerp(a, b, alpha);
    }

    private float[] key(final int index) {
      final float[] out = new float[this.components];
      System.arraycopy(this.values, index * this.components, out, 0, this.components);
      return out;
    }

    private static float[] lerp(final float[] a, final float[] b, final float t) {
      final float[] out = new float[a.length];
      for (int i = 0; i < a.length; i++) {
        out[i] = a[i] + (b[i] - a[i]) * t;
      }
      return out;
    }

    private static float[] slerpArray(final float[] a, final float[] b, final float t) {
      final Quaternionf qa = new Quaternionf(a[0], a[1], a[2], a[3]);
      final Quaternionf qb = new Quaternionf(b[0], b[1], b[2], b[3]);
      final Quaternionf result = new Quaternionf();
      qa.slerp(qb, t, result).normalize(result);
      return new float[] {result.x, result.y, result.z, result.w};
    }
  }

  private static final class TrackBuilder {
    private final int jointIndex;
    private final float[] translations;
    private final float[] rotations;
    private final float[] scales;

    private TrackBuilder(final int jointIndex, final int sampleCount, final BindTransform bind) {
      this.jointIndex = jointIndex;
      this.translations = new float[sampleCount * 3];
      this.rotations = new float[sampleCount * 4];
      this.scales = new float[sampleCount * 3];
      for (int i = 0; i < sampleCount; i++) {
        final int t = i * 3;
        this.translations[t] = bind.tx();
        this.translations[t + 1] = bind.ty();
        this.translations[t + 2] = bind.tz();
        this.scales[t] = bind.sx();
        this.scales[t + 1] = bind.sy();
        this.scales[t + 2] = bind.sz();
        final int r = i * 4;
        this.rotations[r] = bind.qx();
        this.rotations[r + 1] = bind.qy();
        this.rotations[r + 2] = bind.qz();
        this.rotations[r + 3] = bind.qw();
      }
    }

    private static TrackBuilder fromBind(final Joint joint, final int sampleCount) {
      return new TrackBuilder(joint.index(), sampleCount, joint.bind());
    }

    private void apply(final String path, final int sampleIndex, final float[] value) {
      switch (path) {
        case "translation" -> {
          final int b = sampleIndex * 3;
          this.translations[b] = value[0];
          this.translations[b + 1] = value[1];
          this.translations[b + 2] = value[2];
        }
        case "scale" -> {
          final int b = sampleIndex * 3;
          this.scales[b] = value[0];
          this.scales[b + 1] = value[1];
          this.scales[b + 2] = value[2];
        }
        case "rotation" -> {
          final int b = sampleIndex * 4;
          this.rotations[b] = value[0];
          this.rotations[b + 1] = value[1];
          this.rotations[b + 2] = value[2];
          this.rotations[b + 3] = value[3];
        }
        default -> throw new IllegalArgumentException("Unsupported channel path: " + path);
      }
    }
  }
}
