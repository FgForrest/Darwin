SELECT patchName FROM DARWIN_PATCH WHERE componentName = ? AND platform = ? AND finishedOn IS NOT NULL;
