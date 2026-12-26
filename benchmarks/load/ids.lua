-- another row or user in each request
local prefix = "/"

function init(args)
    prefix = args[1]
    math.randomseed(tonumber(tostring(wrk.thread):match("0x(%x+)"), 16) or 1)
end

function request()
    return wrk.format("GET", prefix .. math.random(1, 10000))
end
