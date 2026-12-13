# Build the LCDUI integration against the pinned Java API.
include("${CMAKE_CURRENT_LIST_DIR}/CanvasRendering.cmake")
function(j2meplay_midp_compatibility sources root)
  set(overlays "${CMAKE_CURRENT_BINARY_DIR}/midp-overlays")
  set(files "${${sources}}")
  foreach(name Display Displayable Canvas ChoiceGroup Item List)
    set(source "${root}/javax/microedition/lcdui/${name}.java")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${source}")
    file(READ "${source}" java)
    if(name STREQUAL "Display")
      string(REPLACE [=[            // Pass canvas commands to native (for soft-key display)
            java.util.ArrayList<Command> cmds = d.getCommands();
            NativeBridge.formBegin("", 0); // reset command buffer
            for (int i = 0; i < cmds.size(); i++) {
                Command c = cmds.get(i);
                NativeBridge.formAddCommand(c.getLabel(), c.getCommandType(), c.getPriority(), i);
            }
            NativeBridge.showCanvas();
]=] "" java "${java}")
      string(REPLACE "canvas.repaintPending = true;" "canvas.repaint();" java "${java}")
      string(REPLACE "if (canvas.repaintPending) {" "{" java "${java}")
      string(REPLACE "private Displayable current;" "private volatile Displayable current;" java "${java}")
      string(REPLACE [=[        } else if (d instanceof Form) {
            ((Form) d).showNative();
        } else if (d instanceof List) {
            ((List) d).showNative();
        } else if (d instanceof Alert) {
            ((Alert) d).showNative();
        }]=] [=[        }
        if (current == d) PlayScreen.show(d);]=] java "${java}")
      string(REPLACE "        current = d;" [=[        current = d;
        if (d instanceof Alert && ((Alert) d).nextDisplayable == null && old != d) {
            ((Alert) d).nextDisplayable = old;
        }]=] java "${java}")
      string(REPLACE "            // 2. Handle resumeRequest" "            PlayScreen.drain(this);\n\n            // 2. Handle resumeRequest" java "${java}")
      string(REPLACE [=[                for (int i = 0; i < 4 && !MIDlet.isDestroyRequested(); i++) {
                    Thread.sleep(4);
                }]=] [=[                Displayable visible = current;
                Thread.sleep(visible instanceof Canvas ? ((Canvas) visible).nextPollMillis() : 16);]=] java "${java}")
      string(REPLACE [=[                {
                    canvas.doPaint();
                }]=] "                canvas.doPaint();" java "${java}")
    elseif(name STREQUAL "Canvas")
      j2meplay_canvas_rendering(java)
    elseif(name STREQUAL "Displayable")
      string(REPLACE "public int width = 240;" "public int width = Display.getScreenWidth();" java "${java}")
      string(REPLACE "public int height = 320;" "public int height = Display.getScreenHeight();" java "${java}")
    elseif(name STREQUAL "List")
      string(REPLACE "    public void handleListSelect(int index)" "    int playListType() { return listType; }\n\n    public void handleListSelect(int index)" java "${java}")
    elseif(name STREQUAL "ChoiceGroup")
      string(REPLACE "    public int size()" "    int playChoiceType() { return choiceType; }\n    public int size()" java "${java}")
    elseif(name STREQUAL "Item")
      string(REPLACE "    public void setDefaultCommand(Command cmd) { }" [=[    private Command defaultCommand;
    public void setDefaultCommand(Command cmd) {
        defaultCommand = cmd;
        if (cmd != null && !commands.contains(cmd)) commands.add(cmd);
    }

    ArrayList<Command> getCommands() { return commands; }

    void firePlayCommand(int index) {
        Command command = index == -1 ? defaultCommand :
            (index >= 0 && index < commands.size() ? commands.get(index) : null);
        if (command != null && commandListener != null) commandListener.commandAction(command, this);
    }]=] java "${java}")
    endif()
    file(CONFIGURE OUTPUT "${overlays}/${name}.java" CONTENT "@java@" @ONLY)
    list(REMOVE_ITEM files "${source}")
    list(APPEND files "${overlays}/${name}.java")
  endforeach()
  set(runner "${root}/javax/microedition/shell/MIDletRunner.java")
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${runner}")
  file(READ "${runner}" java)
  string(REPLACE "public class MIDletRunner {" [=[public class MIDletRunner {
    private static native void reportFailure(String failure);

    private static void report(Throwable error) {
        String name = error.getClass().getName();
        String detail = error.getMessage();
        reportFailure(detail == null || detail.length() == 0 ? name : name + ": " + detail);
    }
]=] java "${java}")
  string(REPLACE "        } catch (Exception e) {\n            System.out.println" "        } catch (Throwable e) {\n            report(e);\n            System.out.println" java "${java}")
  string(REPLACE "        } catch (MIDletStateChangeException e) {" "        } catch (MIDletStateChangeException e) {\n            report(e);" java "${java}")
  string(REPLACE "                System.out.println(\"[MIDletRunner] ERROR: No MIDlet class found in manifest\");"
    "                reportFailure(\"JAR thiếu lớp MIDlet trong MANIFEST\");" java "${java}")
  file(CONFIGURE OUTPUT "${overlays}/MIDletRunner.java" CONTENT "@java@" @ONLY)
  list(REMOVE_ITEM files "${runner}")
  list(APPEND files "${overlays}/MIDletRunner.java")
  list(APPEND files "${CMAKE_CURRENT_SOURCE_DIR}/PlayScreen.java" "${CMAKE_CURRENT_SOURCE_DIR}/PlayFrameClock.java")
  set(${sources} "${files}" PARENT_SCOPE)
endfunction()
