using System;
using System.Collections.Generic;
using System.IO;

enum PetGesture { Tap, Drag, ContextMenu }
enum PetGestureAction { None, TogglePanel, OpenPanel, Move, ShowMenu }

sealed class PetGestures {
  public const string DefaultText = "tap = toggle-panel\r\ndrag = move\r\ncontext-menu = show-menu\r\n";
  public static readonly PetGestures Default = Parse(DefaultText);

  readonly Dictionary<PetGesture, PetGestureAction> actions;

  PetGestures(Dictionary<PetGesture, PetGestureAction> actions) { this.actions = actions; }

  public PetGestureAction For(PetGesture gesture) { return actions[gesture]; }

  public static PetGestures Parse(string text) {
    var actions = new Dictionary<PetGesture, PetGestureAction>();
    using (var lines = new StringReader(text)) {
      for (string line = lines.ReadLine(); line != null; line = lines.ReadLine()) {
        line = line.Trim();
        if (line.Length == 0 || line.StartsWith("#", StringComparison.Ordinal)) continue;
        string[] pair = line.Split('=');
        if (pair.Length != 2) throw new FormatException("Expected a gesture and an action.");
        string key = pair[0].Trim(), value = pair[1].Trim();
        PetGesture gesture;
        PetGestureAction action;
        switch (key) {
          case "tap":
            gesture = PetGesture.Tap;
            switch (value) {
              case "toggle-panel": action = PetGestureAction.TogglePanel; break;
              case "open-panel": action = PetGestureAction.OpenPanel; break;
              case "none": action = PetGestureAction.None; break;
              default: throw new FormatException("Unknown tap action.");
            }
            break;
          case "drag":
            gesture = PetGesture.Drag;
            if (value == "move") action = PetGestureAction.Move;
            else if (value == "none") action = PetGestureAction.None;
            else throw new FormatException("Unknown drag action.");
            break;
          case "context-menu":
            gesture = PetGesture.ContextMenu;
            if (value == "show-menu") action = PetGestureAction.ShowMenu;
            else if (value == "none") action = PetGestureAction.None;
            else throw new FormatException("Unknown context-menu action.");
            break;
          default: throw new FormatException("Unknown gesture.");
        }
        if (actions.ContainsKey(gesture)) throw new FormatException("Duplicate gesture.");
        actions.Add(gesture, action);
      }
    }
    if (actions.Count != 3) throw new FormatException("All three gestures must be configured.");
    return new PetGestures(actions);
  }
}

sealed class PetPointer {
  bool moved;
  double startX, startY;

  public bool IsDown { get; private set; }

  public void Press(double x, double y) {
    IsDown = true;
    moved = false;
    startX = x;
    startY = y;
  }

  public bool CrossedDragThreshold(double x, double y) {
    if (!IsDown || moved || Math.Abs(x - startX) + Math.Abs(y - startY) < 5) return false;
    moved = true;
    return true;
  }

  public bool Release(bool inside) {
    bool tap = IsDown && !moved && inside;
    IsDown = false;
    return tap;
  }
}
