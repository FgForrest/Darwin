SELECT componentName, patchName FROM DARWIN_PATCH WHERE platform = ? AND finishedOn IS NOT NULL;
