"""Build a portable two-person talk-show stage with Blender 5.x.

Run: blender -b --python tools/blender/build_talkshow.py
All authored coordinates below use glTF axes: X right, Y up, Z toward audience.
"""
import bpy, math, json, os
from mathutils import Vector
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'assets' / 'talkshow'
OUT.mkdir(parents=True, exist_ok=True)
bpy.ops.object.select_all(action='SELECT')
bpy.ops.object.delete(use_global=False)
for datablocks in (bpy.data.materials, bpy.data.curves, bpy.data.meshes):
    for b in list(datablocks):
        if b.users == 0: datablocks.remove(b)
scene=bpy.context.scene
scene.unit_settings.system='METRIC'
scene.render.engine='CYCLES'
scene.cycles.samples=48
scene.cycles.use_denoising=True
scene.render.resolution_x=1600; scene.render.resolution_y=1000; scene.render.resolution_percentage=100
scene.world.color=(0.12,0.12,0.12)

def pos(p): return (p[0],-p[2],p[1])
def material(name, color, metallic=0, rough=.5, emission=None):
    m=bpy.data.materials.new(name); m.diffuse_color=(*color,1); m.use_nodes=True
    p=next(n for n in m.node_tree.nodes if n.type=='BSDF_PRINCIPLED')
    p.inputs['Base Color'].default_value=(*color,1); p.inputs['Metallic'].default_value=metallic; p.inputs['Roughness'].default_value=rough
    if emission:
        p.inputs['Emission Color'].default_value=(*color,1); p.inputs['Emission Strength'].default_value=emission
    return m
navy=material('Midnight blue velvet',(0.016,0.032,0.082),rough=.8)
navy2=material('Deep blue stage fascia',(0.018,0.025,0.046),rough=.65)
blue=material('Blue satin panels',(0.032,0.075,0.14),metallic=.2,rough=.48)
gold=material('Brushed champagne brass',(0.62,0.36,0.13),metallic=.75,rough=.3)
black=material('Blackened metal',(0.025,0.032,0.041),metallic=.65,rough=.32)
wood=material('Warm walnut',(0.20,0.073,0.036),rough=.38)
cream=material('Letter ivory',(0.89,0.70,0.42),metallic=.3,rough=.35)
light=material('Warm illuminated accents',(1.0,0.43,0.12),rough=.35,emission=2)
pink=material('Rose illuminated accents',(0.78,0.065,0.12),rough=.4,emission=1.0)
floor=material('Stage walnut',(0.105,0.043,0.025),rough=.52)

def empty(name, p=(0,0,0), parent=None):
    o=bpy.data.objects.new(name,None); bpy.context.collection.objects.link(o); o.location=pos(p)
    if parent: o.parent=parent
    return o

def cube(name, p, d, mat, parent, bevel=0):
    bpy.ops.mesh.primitive_cube_add(size=1, location=pos(p)); o=bpy.context.object; o.name=name
    o.dimensions=(d[0],d[2],d[1]); bpy.ops.object.transform_apply(location=False, rotation=False, scale=True)
    if bevel:
        mod=o.modifiers.new('Soft edges','BEVEL'); mod.width=bevel; mod.segments=3
        bpy.context.view_layer.objects.active=o; bpy.ops.object.modifier_apply(modifier=mod.name)
    o.data.materials.append(mat); o.parent=parent
    return o

def cylinder(name, a, b, radius, mat, parent, vertices=16):
    a,b=Vector(pos(a)),Vector(pos(b)); delta=b-a
    bpy.ops.mesh.primitive_cylinder_add(vertices=vertices, radius=radius, depth=delta.length, location=(a+b)/2)
    o=bpy.context.object; o.name=name; o.rotation_euler=delta.to_track_quat('Z','Y').to_euler(); o.data.materials.append(mat); o.parent=parent
    for poly in o.data.polygons: poly.use_smooth=True
    return o

def disc(name,p,r,depth,mat,parent,vertices=48):
    return cylinder(name,(p[0],p[1]-depth/2,p[2]),(p[0],p[1]+depth/2,p[2]),r,mat,parent,vertices)

def label(body,name,p,size,mat,parent):
    c=bpy.data.curves.new(name,'FONT'); c.body=body; c.align_x='CENTER'; c.align_y='CENTER'; c.size=size; c.extrude=.005; c.bevel_depth=.002
    o=bpy.data.objects.new(name,c); bpy.context.collection.objects.link(o); o.location=pos(p); o.rotation_euler=(math.pi/2,0,0); o.data.materials.append(mat); o.parent=parent
    bpy.context.view_layer.objects.active=o; o.select_set(True); bpy.ops.object.convert(target='MESH'); o.select_set(False)
    return o

def merge_group(parent,name):
    # Preserve the semantic empty; join only its own renderable children.
    obs=[o for o in bpy.context.scene.objects if o.parent==parent and o.type=='MESH']
    if not obs: return None
    bpy.ops.object.select_all(action='DESELECT')
    for o in obs: o.select_set(True)
    bpy.context.view_layer.objects.active=obs[0]; bpy.ops.object.join(); obs[0].name=name
    return obs[0]

def move_origin(parent, p):
    """Give semantic parents useful origins without moving their geometry."""
    bpy.context.view_layer.update()
    children = [(child, child.matrix_world.copy()) for child in parent.children]
    parent.location = pos(p)
    bpy.context.view_layer.update()
    for child, world in children:
        child.matrix_world = world

floor_parent=empty('FLOOR')
cube('Platform',(0,-.15,0),(8,.22,4.8),navy2,floor_parent,.04)
cube('Deck',(0,-.018,0),(7.9,.036,4.7),floor,floor_parent,.025)
# Fine brass inlay around the deck, no raised lip at the performers' feet.
for x in [-3.65,3.65]: cube('Deck inlay',(x,-.0005,0),(.014,.001,4.25),gold,floor_parent)
for z in [-2.13,2.13]: cube('Deck inlay',(0,-.0005,z),(7.3,.001,.014),gold,floor_parent)
# Decorate the front fascia with fine illuminated strips.
cube('Front brass trim',(0,-.15,2.404),(7.7,.025,.012),gold,floor_parent,.005)
cube('Front light line',(0,-.08,2.41),(7.5,.012,.01),light,floor_parent,.004)
merge_group(floor_parent,'FLOOR_GEOMETRY')

wall=empty('WALL_NORTH')
cube('Backdrop',(0,1.75,-2.20),(7.8,3.5,.13),navy,wall,.06)
# Vertical ribs and contrasting panels form a theatrical set without extra exterior geometry.
for x in [i*.3 for i in range(-12,13)]:
    cube('Backdrop fluting',(x,1.65,-2.115),(.034,3.18,.055),blue,wall,.014)
for x in [-3.53,-2.85,2.85,3.53]:
    cube('Brass upright',(x,1.72,-2.075),(.035,3.12,.04),gold,wall,.01)
for x in [-3.17,3.17]:
    cube('Rose strip',(x,1.7,-2.065),(.018,2.95,.025),pink,wall,.008)
# Framed central title card. It is mounted to the rear set, not a sky/background plane.
cube('Title panel',(0,2.20,-2.035),(4.12,1.56,.09),navy2,wall,.08)
for x in [-2.02,2.02]: cube('Sign border',(x,2.2,-1.975),(.025,1.44,.025),gold,wall,.008)
for y in [1.49,2.91]: cube('Sign border',(0,y,-1.975),(4.05,.025,.025),gold,wall,.008)
label('TWO VOICES','Sign title',(0,2.38,-1.973),.42,cream,wall)
label('TALK SHOW','Sign subtitle',(0,1.94,-1.973),.24,cream,wall)
for x in [-1.64,1.64]:
    disc('Sign jewel',(x,2.17,-1.948),.06,.015,light,wall,24) # accent seen from overhead as subtle studs
merge_group(wall,'WALL_NORTH_GEOMETRY')

# Tables: no solid front panel; only a thin top and four slender legs.
for side,x in [('LEFT',-1.45),('RIGHT',1.45)]:
    table=empty('FURN_TABLE_'+side)
    cube('Walnut top',(x,.997,.35),(1.4,.046,.60),wood,table,.022)
    cube('Top brass reveal',(x,.969,.35),(1.36,.012,.56),gold,table,.008)
    for ix,dx in enumerate([-.61,.61]):
        for iz,z in enumerate([.10,.60]):
            leg=empty('TABLE_'+side+'_LEG_'+str(ix*2+iz),parent=table)
            cube('Open frame leg',(x+dx,.478,z),(.035,.956,.035),black,leg,.009)
            merge_group(leg,'TABLE_'+side+'_LEG_'+str(ix*2+iz)+'_GEOMETRY')
        cylinder('Side frame low rail',(x+dx,.12,.10),(x+dx,.12,.60),.012,black,table,12)
    # A shallow front bar, not a solid modesty panel.
    cylinder('Front upper rail',(x-.61,.90,.60),(x+.61,.90,.60),.012,black,table,12)
    merge_group(table,'TABLE_'+side+'_GEOMETRY')
    move_origin(table,(x,0,.35))
    mic=empty('PROP_MIC_'+side)
    mx=x+.38
    disc('Microphone base',(mx,1.027,.35),.10,.018,black,mic)
    cylinder('Microphone neck',(mx,1.036,.35),(mx,1.30,.21),.012,black,mic)
    cylinder('Microphone barrel',(mx,1.30,.21),(mx,1.35,.12),.025,black,mic,20)
    cylinder('Microphone grille',(mx,1.35,.12),(mx,1.38,.06),.028,gold,mic,20)
    merge_group(mic,'MIC_'+side+'_GEOMETRY')
    move_origin(mic,(mx,1.027,.35))

anchor_data=[('SPAWN','中央站立点',0,-.90,0),('LEFT_PERFORMER','左侧表演位',-1.45,-.45,0),('RIGHT_PERFORMER','右侧表演位',1.45,-.45,0)]
edges=[['SPAWN','LEFT_PERFORMER'],['SPAWN','RIGHT_PERFORMER']]
anchors=[]
for ident,label_text,x,z,yaw in anchor_data:
    a=empty('ANCHOR_'+ident,(x,0,z)); f=empty('FACING_'+ident,(x,0,z+.5))
    a['anchorId']=ident; a['label']=label_text; a['kind']='stand'; a['contact']='feet'; a['yawDeg']=yaw; a['navigable']=True
    anchors.append(dict(id=ident,node=a.name,label=label_text,kind='stand',contact='feet',gltfPosition=[x,0,z],sdkWorldPosition=[x,-1,z-4],yawDeg=yaw,forward=[0,0,1],navigable=True,facingNode=f.name))

# Preview camera and studio lights; omitted from export.
def point_at(o, p): o.rotation_euler=(Vector(pos(p))-o.location).to_track_quat('-Z','Y').to_euler()
def area(name,p,target,power,color,size):
    data=bpy.data.lights.new(name,'AREA'); data.energy=power; data.color=color; data.shape='DISK'; data.size=size
    o=bpy.data.objects.new(name,data); bpy.context.collection.objects.link(o); o.location=pos(p); point_at(o,target); return o
area('Preview key left',(-4,6,5),(0,1,0),1200,(1,.70,.46),5)
area('Preview softbox right',(4,5,1),(0,1,-1),1000,(.40,.62,1),4)
area('Preview frontal softbox',(0,5,6),(0,1,0),1000,(1,.88,.73),5)
area('Preview backdrop wash',(0,3,0),(0,2,-2.2),300,(1,.25,.12),3)
cam_data=bpy.data.cameras.new('Preview camera'); cam=bpy.data.objects.new('Preview camera',cam_data); bpy.context.collection.objects.link(cam)
cam.location=pos((7.7,5.5,10.9)); point_at(cam,(0,1.25,-.15)); cam_data.type='ORTHO'; cam_data.ortho_scale=11.2; scene.camera=cam
scene.view_settings.view_transform='AgX'
# Export only meshes and semantic empties (not camera, lighting, or world).
bpy.ops.object.select_all(action='DESELECT')
for o in scene.objects:
    if o.type in {'MESH','EMPTY'}: o.select_set(True)
bpy.ops.export_scene.gltf(filepath=str(OUT/'talkshow.glb'),export_format='GLB',use_selection=True,export_extras=True,export_yup=True,export_apply=True)
bpy.ops.object.select_all(action='DESELECT')
bpy.ops.wm.save_as_mainfile(filepath=str(OUT/'talkshow.blend'))
scene.render.filepath=str(OUT/'talkshow_preview.png'); bpy.ops.render.render(write_still=True)

meta=dict(offsetX=0,offsetY=-1,offsetZ=-4,yawDeg=0,bounds=dict(minX=-3.65,maxX=3.65,minZ=-5.85,maxZ=-2.0),spawn=dict(x=0,y=-1,z=-4.9,yawDeg=0))
links={'SPAWN':['LEFT_PERFORMER','RIGHT_PERFORMER'],'LEFT_PERFORMER':['SPAWN'],'RIGHT_PERFORMER':['SPAWN']}
walk={'anchors':[dict(name=i.lower(),x=x,z=z-4,label=lab,labelEn=i.lower().replace('_',' '),links=[v.lower() for v in links[i]]) for i,lab,x,z,yaw in anchor_data]}
group=dict(node='WALL_NORTH',label='舞台后景',role='wall',renderableNodes=['WALL_NORTH_GEOMETRY'],planePointGltf=[0,0,-2.2],outwardNormalGltf=[0,0,-1])
cutaway=dict(schemaVersion=1,units='meters',coordinateSystem=dict(handedness='right',up='+Y',defaultAvatarForward='+Z',blenderToGltf='[x,y,z] -> [x,z,-y]',floorGltfY=0),sdkPlacement=dict(offsetX=0,offsetY=-1,offsetZ=-4,yawDeg=0),groups=[group],alwaysVisibleNodes=['FLOOR'])
inter=dict(schemaVersion=1,title='Two Voices / 双人脱口秀舞台',units='meters',coordinateSystem=dict(handedness='right',up='+Y',defaultAvatarForward='+Z',yaw='degrees about +Y, positive turns +Z toward +X',blenderToGltf='[x,y,z] -> [x,z,-y]',floorGltfY=0),sdkPlacement=dict(offsetX=0,offsetY=-1,offsetZ=-4,yawDeg=0,formula='sdkWorld = gltfPosition + [0,-1,-4]'),poseContract=dict(feet='Foot sole contact, not avatar root; align to the actual avatar and pose.'),objects=[],anchors=anchors,navigation=dict(agentRadius=.22,edges=edges,obstacles=[],limitations='Static graph only; no runtime collision or dynamic avoidance.'),rendering=dict(cutawayGroups=[group],alwaysVisibleNodes=['FLOOR'],previewOnly='Preview lights and camera are not exported.'))
for name,obj in [('talkshow.meta.json',meta),('talkshow.anchors.json',walk),('talkshow.cutaway.json',cutaway),('interactions.json',inter)]:
    (OUT/name).write_text(json.dumps(obj,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
print('Built talkshow at', OUT)
