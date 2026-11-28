using System;
using System.IO;
using System.Reflection;

static class PetGesturesCheck {
  static void Expect(bool condition, string message) {
    if (!condition) throw new InvalidOperationException(message);
  }

  static void Reject(string text) {
    try { PetGestures.Parse(text); }
    catch (FormatException) { return; }
    throw new InvalidOperationException("Accepted an invalid pet gesture profile.");
  }

  static void VerifyNativeReload(string executable) {
    var type = Assembly.LoadFrom(executable).GetType("Pet", true);
    const BindingFlags Private = BindingFlags.Instance | BindingFlags.NonPublic;
    var pet = Activator.CreateInstance(type, true);
    var mapping = type.GetField("gestures", Private);
    var read = type.GetMethod("ReadGestures", Private);
    string file = Path.Combine(Path.GetDirectoryName(executable), "pet-gestures-" + Guid.NewGuid() + ".txt");
    type.GetField("gesturesFile", Private).SetValue(pet, file);
    try {
      File.WriteAllText(file, PetGestures.DefaultText.Replace("toggle-panel", "open-panel"));
      read.Invoke(pet, new object[] { false });
      object custom = mapping.GetValue(pet);
      var resolve = custom.GetType().GetMethod("For");
      object tap = Enum.Parse(resolve.GetParameters()[0].ParameterType, "Tap");
      Expect(resolve.Invoke(custom, new[] { tap }).ToString() == "OpenPanel", "Native pet applied the edited profile.");
      File.WriteAllText(file, "invalid profile");
      File.SetLastWriteTimeUtc(file, DateTime.UtcNow.AddSeconds(5));
      read.Invoke(pet, new object[] { false });
      Expect(Object.ReferenceEquals(custom, mapping.GetValue(pet)), "Native pet kept the last valid profile.");
      Console.WriteLine("PASS Windows native pet reload applied the profile and retained it after invalid input");
    } finally { File.Delete(file); }
  }

  static int Main(string[] args) {
    var defaults = PetGestures.Default;
    Expect(defaults.For(PetGesture.Tap) == PetGestureAction.TogglePanel, "Default tap toggles the panel.");
    Expect(defaults.For(PetGesture.Drag) == PetGestureAction.Move, "Default drag moves the pet.");
    Expect(defaults.For(PetGesture.ContextMenu) == PetGestureAction.ShowMenu, "Default right click opens the menu.");
    var custom = PetGestures.Parse("# custom\ntap = open-panel\ndrag = none\ncontext-menu = show-menu\n");
    Expect(custom.For(PetGesture.Tap) == PetGestureAction.OpenPanel, "Changing tap uses the new action.");
    Expect(custom.For(PetGesture.Drag) == PetGestureAction.None, "Dragging can be disabled.");
    Expect(custom.For(PetGesture.ContextMenu) == defaults.For(PetGesture.ContextMenu), "Right-click binding remains available.");
    Reject("tap = move\ndrag = move\ncontext-menu = show-menu");
    Reject(PetGestures.DefaultText + "tap = none");
    Reject("drag = move\ncontext-menu = show-menu");

    var pointer = new PetPointer();
    pointer.Press(10, 10);
    Expect(!pointer.CrossedDragThreshold(12, 12), "Small motion leaves a tap.");
    Expect(pointer.Release(true) && !pointer.Release(true), "Release delivers one tap.");
    pointer.Press(10, 10);
    Expect(pointer.CrossedDragThreshold(15, 10), "Motion at the threshold starts a drag.");
    Expect(!pointer.CrossedDragThreshold(20, 20), "A drag starts once.");
    Expect(!pointer.Release(true), "Dragging cannot also click, including with the move action disabled.");
    pointer.Press(10, 10);
    Expect(!pointer.Release(false) && !pointer.IsDown, "Releasing outside cancels.");
    Console.WriteLine("PASS Windows gesture profiles and pointer recognition");
    if (args.Length > 0) VerifyNativeReload(args[0]);
    return 0;
  }
}
