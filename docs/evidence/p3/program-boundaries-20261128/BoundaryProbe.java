import dev.stargenesis.api.design.*;
import dev.stargenesis.design.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
public class BoundaryProbe {
 public static void main(String[] args) {
  UUID owner=new UUID(0,1);var deps=new ArrayList<DesignDependency>();var editors=new HashSet<UUID>();
  for(int i=0;i<64;i++){deps.add(new DesignDependency(new DesignId("a:"+"d".repeat(90)+String.format("%03d",i)),"999999.999999.999999","0".repeat(64)));editors.add(new UUID(0,i+2));}
  var meta=new DesignMetadata(new DesignId("test:large"),1,"1.0.0",owner,"s".repeat(512),deps,"",new DesignPermissions(true,true,editors));
  var nodes=new ArrayList<Program.Node>();var edges=new ArrayList<Program.Edge>();String first="b".repeat(64);
  nodes.add(new Program.Node(first,Program.Operation.CONSTANT,Program.ValueType.NONE,Program.ValueType.BOOLEAN,Map.of("value","true")));
  String zero="0".repeat(128),one="0".repeat(127)+"1";
  for(int i=1;i<256;i++){String id="n".repeat(61)+String.format("%03d",i);nodes.add(new Program.Node(id,Program.Operation.VECTOR_SELECT,Program.ValueType.BOOLEAN,Program.ValueType.VECTOR,Map.of("true_dx",one,"true_dy",zero,"false_dx",zero,"false_dy",one)));edges.add(new Program.Edge(first,id));}
  DesignCodec codec=new DesignCodec();
  Program base=new Program(meta,nodes,edges,256);
  int baseBytes=codec.writeEdited(base,owner).getBytes(StandardCharsets.UTF_8).length;
  int remaining=DesignCodec.MAX_DOCUMENT_BYTES-baseBytes;
  for(int i=1;i<nodes.size()&&remaining>0;i++){
   Program.Node previous=nodes.get(i);var parameters=new TreeMap<>(previous.parameters());
   for(String key:List.copyOf(parameters.keySet())){
    char[] chars=parameters.get(key).toCharArray();
    for(int j=0;j<chars.length&&remaining>0;j++)if(chars[j]=='0'){chars[j]='\u0660';remaining--;}
    parameters.put(key,new String(chars));
   }
   nodes.set(i,new Program.Node(previous.id(),previous.operation(),previous.inputType(),previous.outputType(),parameters));
  }
  if(remaining!=0)throw new AssertionError();
  Program near=new Program(meta,nodes,edges,256);
  String signed=codec.writeEdited(near,owner);
  System.out.println("at_limit="+signed.getBytes(StandardCharsets.UTF_8).length+",loads="+(codec.load(signed)!=null));
  Program valid=(Program)codec.load(signed);
  var editor=ProgramEditorSession.edit(owner,valid);
  byte[] before=editor.encodeCheckpoint(codec);
  String id=nodes.getLast().id();
  editor.updateParameters(id,Map.of("true_dx","\u0660"+one.substring(1)));
  System.out.println("edit_changed="+!Arrays.equals(before,editor.encodeCheckpoint(codec)));
  String tooLarge=codec.writeEdited(editor.draft(),owner);
  System.out.println("sealed_bytes="+tooLarge.getBytes(StandardCharsets.UTF_8).length);
  try{codec.load(tooLarge);System.out.println("load=yes");}catch(IllegalArgumentException e){System.out.println("load_rejected="+e.getMessage());}
  try{ProgramEditorSession.resume(owner,editor.encodeCheckpoint(codec),codec);System.out.println("resume=yes");}catch(IllegalArgumentException e){System.out.println("resume_rejected="+e.getMessage());}
 }
}
