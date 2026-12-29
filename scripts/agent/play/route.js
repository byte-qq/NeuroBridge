function main() {
  var home=point(a.home), via=a.via && point(a.via), radius=integer(a.radius,1,0,8);
  swimming=a.allowWater===true;
  var reason=travel(home,radius,via);
  var end=landing(home,radius,false);
  out.reached=end.ok;
  return reason || (end.ok ? null : end.reason);
}
