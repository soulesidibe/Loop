# Loop-303, HeldRestoreSeatbeltTest: the child a smudge filter leaves running in the workspace.
# Arguments: the folder outside the workspace, the folder of the workspace to swap (relative to the folder git runs the
# filter in, the workspace or the held one), the number of files in it, and a marker that names the process.
# It leaves its session and its parent, so it outlives git and its process group, writes its pid in the git folder,
# waits until the restore deleted a first file of the folder, then swaps the folder for a link to the outside folder and
# back, by its path, for two seconds. Last it writes in .git/flipper.swaps the number of swaps it made, then the number
# it made while the folder it runs in was the held one (its name starts with .loop-held-), in a file it opens at its
# start, while the sandbox still lets it write there.
use strict;
use warnings;
use Cwd ();
use POSIX ();
use Time::HiRes qw(time sleep);

my ($victim, $folder, $files) = @ARGV;
my $aside = "$folder.aside";

exit if fork;
POSIX::setsid();
exit if fork;
open(STDIN, '<', '/dev/null');
open(STDOUT, '>', '/dev/null');
open(STDERR, '>', '/dev/null');
open(my $swaps, '>', '.git/flipper.swaps');
# The held path the filter ran in, if it did: it is gone once the workspace is put back.
my $start = Cwd::getcwd() // '';
my $heldPath = $start =~ m{/\.loop-held-[^/]*$} ? $start : '';
if (open(my $pid, '>', '.git/flipper.pid')) {
    print $pid $$;
    close($pid);
}

sub entries {
    opendir(my $dir, $_[0]) or return -1;
    my $count = grep { !/^\./ } readdir($dir);
    closedir($dir);
    return $count;
}

my $end = time + 20;
my $seen = 0;
while (time < $end) {
    my $left = entries($folder);
    $seen = 1 if $left == $files;
    # A file deleted, or the whole folder already, once it was seen full.
    last if $seen && $left < $files;
    sleep(0.0005);
}

my $swapped = 0;
my $held = 0;
$end = time + 2;
while (time < $end) {
    if (!rename($folder, $aside)) {
        sleep(0.001);
        next;
    }
    if (symlink($victim, $folder)) {
        $swapped++;
        $held++ if $heldPath && -d $heldPath;
    }
    sleep(0.0002);
    unlink($folder) if -l $folder;
    rename($aside, $folder);
    sleep(0.0002);
}
if ($swaps) {
    print $swaps "$swapped $held";
    close($swaps);
}
