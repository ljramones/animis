module org.dynamisengine.animis.runtime {
  requires org.dynamisengine.animis;
  requires org.dynamisengine.vectrix;
  requires org.dynamisengine.collision;

  exports org.dynamisengine.animis.runtime.api;
  exports org.dynamisengine.animis.runtime.pose;
  exports org.dynamisengine.animis.runtime.ik;
  exports org.dynamisengine.animis.runtime.physics;
  exports org.dynamisengine.animis.runtime.secondary;
  exports org.dynamisengine.animis.runtime.warp;
  exports org.dynamisengine.animis.runtime.skinning;
  exports org.dynamisengine.animis.runtime.transform;
}
